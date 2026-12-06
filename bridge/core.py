from __future__ import annotations

import hashlib
import json
import math
import re
import sqlite3
import threading
import time
import unicodedata
import uuid
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any


TARGET_LANGUAGES = {"zh", "ja", "fr"}
MAX_VISIBILITY_TRACKS = 10_000
_HAN = re.compile(r"[\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff]")
_KANA = re.compile(r"[\u3040-\u30ff\u31f0-\u31ff]")
_CJK = re.compile(r"[\u3040-\u30ff\u31f0-\u31ff\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff]")
_LATIN = re.compile(r"[A-Za-zÀ-ÖØ-öø-ÿŒœÆæ]", re.I)
_SENTENCE_SPLIT = re.compile(r"(?<=[.!?。！？…])\s+|[\r\n]+")
_URL = re.compile(r"https?://\S+|www\.\S+", re.I)
_FRENCH_MARKERS = set("àâçéèêëîïôùûüÿœæ").union("ÀÂÇÉÈÊËÎÏÔÙÛÜŸŒÆ")
_FRENCH_WORDS = {
    "alors", "avec", "bonjour", "c'est", "dans", "des", "elle", "elles", "est",
    "être", "fait", "je", "nous", "pas", "pour", "que", "qui", "quoi", "suis",
    "vous", "une", "mais", "parce", "comment", "pourquoi", "merci", "oui", "non",
    "le", "la", "les", "un", "du", "au", "aux", "mon", "ma", "mes", "ton", "ça",
    "rendez-vous", "aujourd'hui", "d'accord", "bientôt", "voilà", "très", "où", "quand",
}
_FRENCH_SHORT_ITEMS = {
    "bonjour", "merci", "oui", "non", "au revoir", "rendez-vous", "d'accord",
    "c'est", "c'est bon", "s'il vous plaît", "à bientôt", "j'aime", "j'adore", "mais",
}
_FRENCH_SHORT_PATTERN = re.compile(
    r"(?<![A-Za-zÀ-ÖØ-öø-ÿŒœÆæ])(?:" + "|".join(
        re.escape(item) for item in sorted(_FRENCH_SHORT_ITEMS, key=len, reverse=True)
    ) + r")(?:[,.!?…])?(?![A-Za-zÀ-ÖØ-öø-ÿŒœÆæ])",
    re.I,
)
_ENGLISH_MARKERS = {
    "the", "and", "this", "that", "with", "you", "your", "what", "when", "where",
    "is", "are", "for", "from", "but", "not", "i", "we", "they", "he", "she", "it",
    "my", "our", "their", "them", "these", "those", "there", "here", "then", "than",
    "to", "of", "by", "in", "at", "if", "because", "while", "although", "though",
    "would", "could", "should", "will", "can", "do", "does", "did", "have", "has",
    "had", "was", "were", "been", "being", "also", "just", "only", "very", "good",
    "bad", "test", "example", "article", "settings", "feature", "showed", "saw", "see",
    "like", "love", "think", "know", "want", "need", "make", "take", "get", "got",
    "said", "says", "tell", "told", "went", "go", "come", "came", "left", "use", "used",
    "open", "close", "right", "please", "hello", "thanks", "thank", "new", "old",
    "useful", "english", "sentence", "page", "screen", "button", "click", "check",
    "you'll", "you've", "you're", "you'd", "i'm", "i've", "i'll", "don't", "doesn't",
    "didn't", "it's", "we're", "they're", "he's", "she's", "can't", "won't",
}
_LATIN_TOKEN = re.compile(r"[A-Za-zÀ-ÖØ-öø-ÿŒœÆæ]+(?:['’][A-Za-zÀ-ÖØ-öø-ÿŒœÆæ]+)*(?:-[A-Za-zÀ-ÖØ-öø-ÿŒœÆæ]+)*")
_TRADITIONAL_ONLY = set("體國學會時發現說這為麼點門開關讀聽書車電腦臺裡與無經過")
_SIMPLIFIED_ONLY = set("体国学会时发现说这为么点东门开关语读听书车电后里与无长经过")
_ZH_CONTEXT_CUES = ("今天", "明天", "公園", "公园", "晚上", "回家", "我們", "我们", "學校", "学校", "現在", "现在", "出發", "出发",
                    "看到", "消息", "中文", "這是", "这是", "我在", "我們在", "我们在")


@dataclass(frozen=True)
class CaptureEvent:
    event_id: str
    timestamp: float
    source: str
    application_id: str
    raw_text: str
    confidence: float | None = None
    content_id: str | None = None
    language_hint: str | None = None
    is_snapshot: bool = True
    visibility_id: str | None = None
    # Some capture adapters publish only after their own stabilization gate.
    # These events can enter the shared filter directly without waiting for a
    # second identical observation that the source may never emit.
    is_final: bool = False

    def __post_init__(self) -> None:
        # Python's json module accepts non-standard NaN/Infinity tokens by
        # default. Reject malformed clocks at the shared event boundary.
        if isinstance(self.timestamp, bool) or not isinstance(self.timestamp, (int, float)) or not math.isfinite(self.timestamp):
            raise ValueError("capture timestamp must be a finite number")

    @classmethod
    def from_dict(cls, value: dict[str, Any]) -> "CaptureEvent":
        return cls(**{key: value[key] for key in cls.__dataclass_fields__ if key in value})


@dataclass(frozen=True)
class SegmentDecision:
    text: str
    accepted: bool
    language: str | None
    confidence: float
    reason: str
    digest: str
    queue_id: int | None = None


@dataclass(frozen=True)
class DuplicatePolicy:
    """Controls resubmission after a text has been successfully delivered."""

    ttl_seconds: float | None = 3600.0
    scope: str = "language_global"
    require_reappearance: bool = True
    absence_grace_seconds: float = 1.5

    def __post_init__(self) -> None:
        if self.ttl_seconds is not None and (not math.isfinite(self.ttl_seconds) or self.ttl_seconds < 0):
            raise ValueError("ttl_seconds must be non-negative or None")
        if self.scope not in {"language_global", "application", "session"}:
            raise ValueError("scope must be language_global, application, or session")
        if not math.isfinite(self.absence_grace_seconds) or self.absence_grace_seconds < 0:
            raise ValueError("absence_grace_seconds must be non-negative")


def normalize(text: str) -> str:
    text = unicodedata.normalize("NFKC", text)
    text = text.replace("\u200b", "").replace("\ufeff", "")
    text = _URL.sub(" ", text)
    text = re.sub(r"[\t\u00a0 ]+", " ", text)
    text = re.sub(r"\s+([,.;:!?，。；：！？、])", r"\1", text)
    return text.strip()


def _script_counts(text: str) -> tuple[int, int, int, int]:
    return (len(_HAN.findall(text)), len(_KANA.findall(text)),
            sum(c in _FRENCH_MARKERS for c in text), len(_LATIN.findall(text)))


def _classify(text: str, target: str) -> tuple[str | None, float, str]:
    han, kana, accents, latin = _script_counts(text)
    if target == "ja":
        if kana and han + kana >= 2:
            return "ja", min(0.99, 0.78 + kana / max(1, han + kana) * 0.2), "kana-script"
        if han >= 2:
            # Long Han-only blocks can be captured as a selected-target prior,
            # but remain explicitly low-confidence: Han script cannot tell
            # Japanese kanji from Chinese without lexical/context evidence.
            if han >= 8:
                return "ja", 0.57, "han-only-selected-target-prior"
            return None, 0.35, "ambiguous-han-only"
        return None, 0.08, "no-japanese-script"
    if target == "zh":
        if kana:
            return None, 0.99, "japanese-kana-present"
        if han >= 2:
            latin_tokens = list(_LATIN_TOKEN.finditer(text))
            contextual_cues = sum(text.count(cue) for cue in _ZH_CONTEXT_CUES)
            if contextual_cues >= 2:
                return "zh", 0.78, "chinese-lexical-context"
            distinctive = sum(c in _TRADITIONAL_ONLY or c in _SIMPLIFIED_ONLY for c in text)
            # A lone shared Han word is not enough evidence. Require more than
            # a common name marker (e.g. 東 in 東京); distinctive simplified or
            # traditional forms plus sentence context are only a lightweight
            # prior, not a general Chinese/Japanese classifier.
            if distinctive == 0 or (han < 4 and distinctive < 2):
                if han >= 8:
                    return "zh", 0.57, "han-only-selected-target-prior"
                return None, 0.45, "ambiguous-han-only"
            conf = min(0.97, 0.62 + 0.08 * distinctive + 0.02 * (han - 2))
            return "zh", conf, "han-script"
        return None, 0.2, "insufficient-han-context"
    if target == "fr":
        if han or kana:
            return None, 0.98, "non-latin-script"
        short_form = normalized_french_form(text)
        if short_form in _FRENCH_SHORT_ITEMS:
            return "fr", 0.92, "distinctive-french-short-form"
        words = {w.lower().strip("'’-_") for w in re.findall(r"[\w'’À-ÿŒœÆæ-]+", text, re.UNICODE)}
        f = len(words & _FRENCH_WORDS)
        en = len(words & _ENGLISH_MARKERS)
        if not latin:
            return None, 0.05, "no-latin-text"
        if accents:
            return ("fr", 0.82 if f or len(words) < 5 else 0.72, "french-diacritic") if en <= f else (None, 0.8, "english-context")
        if f >= 1 and f > en:
            return "fr", min(0.88, 0.66 + 0.08 * f), "french-lexical-cues"
        if en and en >= f:
            return None, min(0.95, 0.72 + 0.04 * en), "english-context"
        return None, 0.32, "ambiguous-latin-text"
    return None, 0.0, "unsupported-target"


def classify_segment(text: str, target: str) -> SegmentDecision:
    normalized = normalize(text)
    digest = hashlib.sha256(normalized.casefold().encode("utf-8")).hexdigest()
    if not normalized:
        return SegmentDecision(normalized, False, None, 0.0, "empty", digest)
    if len(normalized) < 2 and not (_LATIN.search(normalized) or _HAN.search(normalized) or _KANA.search(normalized)):
        return SegmentDecision(normalized, False, None, 0.0, "noise", digest)
    language, confidence, reason = _classify(normalized, target)
    accepted = language == target and confidence >= (0.65 if target == "fr" else 0.55)
    return SegmentDecision(normalized, accepted, language, confidence, reason if accepted else f"rejected:{reason}", digest)


def normalized_french_form(text: str) -> str:
    """Normalize punctuation around a short French expression for exact matching."""
    return normalize(text).casefold().strip(" \t\r\n.,;:!?…—–-()[]{}\"“”'’")


def _has_english_marker(text: str) -> bool:
    return any(match.group(0).casefold() in _ENGLISH_MARKERS for match in _LATIN_TOKEN.finditer(text))


def _split_french_mixed_sentence(text: str) -> list[str]:
    """Separate runs around strong English anchor words in a mixed Latin block.

    The anchor words are emitted as their own spans so they can be rejected by
    the ordinary classifier. Adjacent text remains intact, preserving French
    context and Latin names inside an otherwise French span.
    """
    matches = [match for match in _LATIN_TOKEN.finditer(text)
               if match.group(0).casefold() in _ENGLISH_MARKERS]
    # Keep known short French vocabulary separate from English anchors.
    matches.extend(_FRENCH_SHORT_PATTERN.finditer(text))
    matches.sort(key=lambda match: (match.start(), -(match.end() - match.start())))
    non_overlapping = []
    for match in matches:
        if non_overlapping and match.start() < non_overlapping[-1].end():
            continue
        non_overlapping.append(match)
    matches = non_overlapping
    if not matches:
        return [text]
    spans: list[str] = []
    cursor = 0
    for match in matches:
        before = normalize(text[cursor:match.start()]).lstrip(" \t\r\n:;,-—–")
        if before:
            spans.append(before)
        spans.append(match.group(0))
        cursor = match.end()
    tail = normalize(text[cursor:]).lstrip(" \t\r\n:;,-—–")
    if tail:
        spans.append(tail)
    return spans


def _split_cjk_mixed_sentence(text: str, target: str) -> list[str]:
    """Keep the target-script span and isolate English anchors from CJK text.

    This prevents a Japanese/Chinese sentence embedded in English UI or prose
    from carrying the surrounding English into Migaku. Latin names inside a
    CJK span (for example ``Discord`` in a Chinese sentence) are preserved;
    common English function/content words are isolated for ordinary rejection.
    """
    chars = list((_CJK if target == "ja" else _HAN).finditer(text))
    if not chars:
        return [text]
    start, end = chars[0].start(), chars[-1].end()
    # Keep punctuation attached to the target sentence when it immediately
    # follows its final CJK character, while dropping trailing English prose.
    while end < len(text) and text[end] in "。！？!?…」』】）)]}”’\"'":
        end += 1
    target_span = text[start:end]
    markers = [match for match in _LATIN_TOKEN.finditer(target_span)
               if match.group(0).casefold() in _ENGLISH_MARKERS]
    if not markers:
        return [target_span]
    spans: list[str] = []
    cursor = 0
    for match in markers:
        before = normalize(target_span[cursor:match.start()]).strip(" \t\r\n:;,-—–")
        if before:
            spans.append(before)
        spans.append(match.group(0))
        cursor = match.end()
    tail = normalize(target_span[cursor:]).strip(" \t\r\n:;,-—–")
    if tail:
        spans.append(tail)
    return spans


def _strong_french_mixed_span(text: str) -> bool:
    """Require strong French evidence when recovering a span from mixed text."""
    form = normalized_french_form(text)
    if form in _FRENCH_SHORT_ITEMS:
        return True
    if _has_english_marker(text):
        return False
    han, kana, accents, _latin = _script_counts(text)
    if han or kana:
        return False
    words = {w.lower().strip("'’-_") for w in re.findall(r"[\w'’À-ÿŒœÆæ-]+", text, re.UNICODE)}
    french_cues = len(words & _FRENCH_WORDS)
    # Diacritics plus a French lexical cue or two independent French cues are
    # enough to retain a phrase; a lone weak cue inside English is not.
    return (accents > 0 and french_cues > 0) or french_cues >= 2


def _segment_text_with_context(text: str, target: str) -> list[tuple[str, bool]]:
    """Return sentence-sized spans and whether they came from a mixed block."""
    output: list[tuple[str, bool]] = []
    sentences = [part for raw in _SENTENCE_SPLIT.split(text) if (part := normalize(raw))]
    for sentence in sentences:
        if target == "fr" and _has_english_marker(sentence):
            output.extend((span, True) for span in _split_french_mixed_sentence(sentence))
        elif target in {"zh", "ja"} and _has_english_marker(sentence) and (
            _HAN.search(sentence) or (target == "ja" and _KANA.search(sentence))
        ):
            output.extend((span, False) for span in _split_cjk_mixed_sentence(sentence, target))
        else:
            output.append((sentence, False))
    return output


def _join_wrapped_ocr_lines(text: str, target: str) -> str:
    """Join conservative French OCR soft-wraps without merging separate blocks.

    Kimochi scan events contain plain OCR text rather than line geometry. A
    wrapped French sentence commonly continues with a lowercase word on the
    next OCR row. Join only that case, and only when the prior row does not end
    in sentence or clause punctuation. Other line breaks remain boundaries.
    """
    if target != "fr" or "\n" not in text and "\r" not in text:
        return text
    rows = [row.strip() for row in re.split(r"\r\n|\r|\n", text)]
    joined: list[str] = []
    terminal = frozenset(".!?…;:。！？")
    lowercase_start = re.compile(r"^[a-zàâçéèêëîïôùûüÿœæ]")
    for row in rows:
        if not row:
            continue
        if joined and not joined[-1].rstrip().endswith(tuple(terminal)) and lowercase_start.match(row):
            joined[-1] = joined[-1].rstrip() + " " + row
        else:
            joined.append(row)
    return "\n".join(joined)


def segment_text(text: str, target: str | None = None) -> list[str]:
    """Split into sentences; French-target mode also isolates English-anchored spans."""
    return [segment for segment, _mixed in _segment_text_with_context(text, target or "")]


class Processor:
    def __init__(self, target: str, stable_ms: int = 700, db_path: str | Path = ":memory:",
                 duplicate_policy: DuplicatePolicy | None = None,
                 minimum_confidence: float = 0.65):
        if target not in TARGET_LANGUAGES:
            raise ValueError(f"target must be one of {sorted(TARGET_LANGUAGES)}")
        if isinstance(minimum_confidence, bool) or not isinstance(minimum_confidence, (int, float)) or not math.isfinite(minimum_confidence) or not 0 <= minimum_confidence <= 1:
            raise ValueError("minimum_confidence must be a finite number from 0 to 1")
        self.target = target
        self.stable_seconds = stable_ms / 1000
        self.duplicate_policy = duplicate_policy or DuplicatePolicy()
        self.minimum_confidence = float(minimum_confidence)
        self.session_id = uuid.uuid4().hex
        self.pending: dict[str, tuple[float, str, CaptureEvent]] = {}
        self.visible_by_surface: dict[str, set[str]] = {}
        self.absent_since: dict[tuple[str, str], float] = {}
        self.reappeared_at: dict[tuple[str, str], float] = {}
        self.lock = threading.RLock()
        self.db = sqlite3.connect(str(db_path), check_same_thread=False)
        self._closed = False
        self._initialize_db()

    def close(self) -> None:
        with self.lock:
            if not self._closed:
                self.db.close()
                self._closed = True

    def __enter__(self) -> "Processor":
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        self.close()

    def _initialize_db(self) -> None:
        """Create the retryable queue and migrate the original digest-keyed table."""
        old = self.db.execute("SELECT sql FROM sqlite_master WHERE type='table' AND name='queue'").fetchone()
        normalized_sql = re.sub(r"\s+", "", (old[0] or "")).lower() if old else ""
        if old and "primarykey(digest,language)" in normalized_sql:
            # Normalize SQL whitespace before comparing; the v1 schema allowed
            # only one row per digest forever, preventing TTL-based resubmission.
            self.db.execute("ALTER TABLE queue RENAME TO queue_v1")
            self._create_queue()
            self.db.execute("""INSERT INTO queue(digest,language,text,first_seen,source,app_id,status)
                SELECT digest,language,text,first_seen,source,app_id,status FROM queue_v1""")
            self.db.execute("DROP TABLE queue_v1")
        else:
            self._create_queue()
        self.db.execute("""CREATE TABLE IF NOT EXISTS duplicate_history (
            scope_key TEXT NOT NULL, language TEXT NOT NULL, digest TEXT NOT NULL,
            delivered_at REAL NOT NULL, visibility_id TEXT,
            PRIMARY KEY(scope_key, language, digest))""")
        self.db.commit()

    def _create_queue(self) -> None:
        self.db.execute("""CREATE TABLE IF NOT EXISTS queue (
            id INTEGER PRIMARY KEY AUTOINCREMENT, digest TEXT NOT NULL,
            language TEXT NOT NULL, text TEXT NOT NULL, first_seen REAL NOT NULL,
            source TEXT NOT NULL, app_id TEXT NOT NULL,
            status TEXT NOT NULL DEFAULT 'queued', scope_key TEXT NOT NULL DEFAULT '*',
            visibility_id TEXT, delivered_at REAL)""")
        self.db.execute("CREATE INDEX IF NOT EXISTS queue_digest_status ON queue(language,digest,status)")

    def _scope_key(self, event: CaptureEvent) -> str:
        if self.duplicate_policy.scope == "application":
            return event.application_id
        if self.duplicate_policy.scope == "session":
            return self.session_id
        return "*"

    @staticmethod
    def _visibility_id(event: CaptureEvent) -> str:
        return event.visibility_id or f"{event.application_id}\0{event.source}"

    def _observe_snapshot(self, surface: str, digests: set[str], now: float) -> None:
        previous = self.visible_by_surface.get(surface, set())
        for digest in previous - digests:
            self.absent_since.setdefault((surface, digest), now)
        for digest in digests:
            key = (surface, digest)
            absent_at = self.absent_since.pop(key, None)
            if digest in previous:
                continue
            if absent_at is not None and now - absent_at >= self.duplicate_policy.absence_grace_seconds:
                self.reappeared_at[key] = now
        self.visible_by_surface[surface] = set(digests)
        if not digests:
            self.visible_by_surface.pop(surface, None)
        if len(self.absent_since) > MAX_VISIBILITY_TRACKS:
            oldest = sorted(self.absent_since, key=self.absent_since.get)[:len(self.absent_since) - MAX_VISIBILITY_TRACKS]
            for key in oldest:
                self.absent_since.pop(key, None)
        if len(self.reappeared_at) > MAX_VISIBILITY_TRACKS:
            oldest = sorted(self.reappeared_at, key=self.reappeared_at.get)[:len(self.reappeared_at) - MAX_VISIBILITY_TRACKS]
            for key in oldest:
                self.reappeared_at.pop(key, None)

    def _duplicate_reason(self, decision: SegmentDecision, event: CaptureEvent,
                          now: float, scope_key: str) -> str | None:
        pending = self.db.execute("""SELECT 1 FROM queue WHERE language=? AND digest=?
            AND scope_key=? AND status IN ('queued','delivering') LIMIT 1""",
            (self.target, decision.digest, scope_key)).fetchone()
        if pending:
            return "duplicate_queued"
        history = self.db.execute("""SELECT delivered_at,visibility_id FROM duplicate_history
            WHERE scope_key=? AND language=? AND digest=?""",
            (scope_key, self.target, decision.digest)).fetchone()
        if not history:
            return None
        delivered_at, old_surface = history
        ttl = self.duplicate_policy.ttl_seconds
        if ttl is None:
            return "duplicate_never"
        if now - delivered_at < ttl:
            return "duplicate_ttl"
        if self.duplicate_policy.require_reappearance and event.is_snapshot:
            surface = self._visibility_id(event)
            key = (surface, decision.digest)
            reappeared_at = self.reappeared_at.get(key)
            if reappeared_at is None or reappeared_at < delivered_at + ttl:
                return "duplicate_waiting_for_reappearance"
        return None

    def process(self, event: CaptureEvent, now: float | None = None) -> list[SegmentDecision]:
        with self.lock:
            if self._closed:
                raise RuntimeError("processor is closed")
            if now is not None and (isinstance(now, bool) or not isinstance(now, (int, float)) or not math.isfinite(now)):
                raise ValueError("processing time must be a finite number")
            return self._process(event, now)

    def _process(self, event: CaptureEvent, now: float | None = None) -> list[SegmentDecision]:
        now = event.timestamp if now is None else now
        out: list[SegmentDecision] = []
        classified = []
        raw_text = event.raw_text
        if event.source.startswith(("kimochi:scan:", "kimochi:line:ocr")):
            raw_text = _join_wrapped_ocr_lines(raw_text, self.target)
        for segment, mixed in _segment_text_with_context(raw_text, self.target):
            decision = classify_segment(segment, self.target)
            if mixed and decision.accepted and not _strong_french_mixed_span(segment):
                decision = SegmentDecision(
                    decision.text, False, decision.language, decision.confidence,
                    "rejected:weak-french-span-in-mixed-block", decision.digest,
                )
            if decision.accepted and decision.confidence < self.minimum_confidence:
                decision = SegmentDecision(
                    decision.text, False, decision.language, decision.confidence,
                    "rejected:below-minimum-confidence", decision.digest,
                )
            classified.append((segment, decision))
        if event.is_snapshot:
            visible = {decision.digest for _, decision in classified if decision.accepted}
            self._observe_snapshot(self._visibility_id(event), visible, now)
        scope_key = self._scope_key(event)
        for segment, decision in classified:
            if not decision.accepted:
                out.append(decision)
                continue
            key = f"{event.application_id}\0{event.source}\0{event.content_id or ''}\0{decision.digest}"
            duplicate_reason = self._duplicate_reason(decision, event, now, scope_key)
            if duplicate_reason:
                self.pending.pop(key, None)
                out.append(SegmentDecision(decision.text, False, decision.language, decision.confidence,
                                           duplicate_reason, decision.digest))
                continue
            previous = self.pending.get(key)
            if event.is_final:
                cursor = self.db.execute("""INSERT INTO queue
                    (digest,language,text,first_seen,source,app_id,scope_key,visibility_id)
                    VALUES(?,?,?,?,?,?,?,?)""",
                    (decision.digest, self.target, decision.text, now, event.source,
                     event.application_id, scope_key, self._visibility_id(event)))
                self.db.commit()
                self.pending.pop(key, None)
                out.append(SegmentDecision(decision.text, True, decision.language, decision.confidence,
                                           "queued_final", decision.digest, cursor.lastrowid))
                continue
            if previous is None or previous[1] != decision.text:
                self.pending[key] = (now, decision.text, event)
                out.append(SegmentDecision(decision.text, False, decision.language, decision.confidence, "stabilizing", decision.digest))
                continue
            if now - previous[0] < self.stable_seconds:
                out.append(SegmentDecision(decision.text, False, decision.language, decision.confidence, "stabilizing", decision.digest))
                continue
            cursor = self.db.execute("""INSERT INTO queue
                (digest,language,text,first_seen,source,app_id,scope_key,visibility_id)
                VALUES(?,?,?,?,?,?,?,?)""",
                (decision.digest, self.target, decision.text, now, event.source,
                 event.application_id, scope_key, self._visibility_id(event)))
            self.db.commit()
            self.pending.pop(key, None)
            out.append(SegmentDecision(decision.text, True, decision.language, decision.confidence,
                                       "queued", decision.digest, cursor.lastrowid))
        return out

    def mark_delivered(self, digest: str, now: float | None = None, queue_id: int | None = None) -> bool:
        """Record a successful receiver handoff; TTL starts here, not at capture."""
        with self.lock:
            if self._closed:
                raise RuntimeError("processor is closed")
            return self._mark_delivered(digest, now, queue_id)

    def _mark_delivered(self, digest: str, now: float | None, queue_id: int | None) -> bool:
        now = time.time() if now is None else now
        if queue_id is None:
            row = self.db.execute("""SELECT id,language,scope_key,visibility_id FROM queue
                WHERE digest=? AND language=? AND status='queued' ORDER BY id LIMIT 1""",
                (digest, self.target)).fetchone()
        else:
            row = self.db.execute("""SELECT id,language,scope_key,visibility_id FROM queue
                WHERE digest=? AND language=? AND status='queued' AND id=?""",
                (digest, self.target, queue_id)).fetchone()
        if not row:
            return False
        queue_id, language, scope_key, surface = row
        self.db.execute("UPDATE queue SET status='delivered',delivered_at=? WHERE id=?", (now, queue_id))
        self.db.execute("""INSERT INTO duplicate_history(scope_key,language,digest,delivered_at,visibility_id)
            VALUES(?,?,?,?,?) ON CONFLICT(scope_key,language,digest) DO UPDATE SET
            delivered_at=excluded.delivered_at,visibility_id=excluded.visibility_id""",
            (scope_key, language, digest, now, surface))
        if surface:
            self.reappeared_at.pop((surface, digest), None)
        self.db.commit()
        return True

    def mark_failed(self, digest: str, queue_id: int | None = None) -> bool:
        """Release an undelivered queue item so capture can retry it."""
        with self.lock:
            if self._closed:
                raise RuntimeError("processor is closed")
            return self._mark_failed(digest, queue_id)

    def _mark_failed(self, digest: str, queue_id: int | None) -> bool:
        if queue_id is None:
            cursor = self.db.execute("""UPDATE queue SET status='failed' WHERE id=(
                SELECT id FROM queue WHERE digest=? AND language=?
                AND status IN ('queued','delivering') ORDER BY id LIMIT 1)""",
                (digest, self.target))
        else:
            cursor = self.db.execute("""UPDATE queue SET status='failed' WHERE id=? AND digest=?
                AND language=? AND status IN ('queued','delivering')""",
                (queue_id, digest, self.target))
        self.db.commit()
        return cursor.rowcount > 0

    def clear_duplicate_history(self) -> None:
        with self.lock:
            if self._closed:
                raise RuntimeError("processor is closed")
            self.db.execute("DELETE FROM duplicate_history")
            self.reappeared_at.clear()
            self.db.commit()

    def queued(self) -> list[dict[str, Any]]:
        with self.lock:
            if self._closed:
                raise RuntimeError("processor is closed")
            rows = self.db.execute("SELECT id,digest,text,language,first_seen,source,app_id,status FROM queue WHERE status='queued' ORDER BY first_seen,id").fetchall()
            keys = ("queue_id", "digest", "text", "language", "first_seen", "source", "application_id", "status")
            return [dict(zip(keys, row)) for row in rows]


def event_to_dict(event: CaptureEvent) -> dict[str, Any]:
    return asdict(event)


def decision_to_dict(decision: SegmentDecision) -> dict[str, Any]:
    return asdict(decision)
