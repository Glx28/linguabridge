# App-specific OCR tuning

LinguaBridge's app-specific OCR workbench is available from the advanced controls.
It lists installed launcher apps by display name and icon, supports searching by
name or package identifier, and persists OCR overrides by package identifier.
The current app profile inherits any untouched value from the global OCR settings.
Resetting a profile removes only that package's overrides.

## Live preview and group marking

Keep the selected source app visible while the workbench is open to receive live
accessibility/OCR observations. The preview is in-memory only and is not written
to capture history or diagnostic logs. Every target-language OCR group is shown
immediately as its recognized text inside a separate outlined container. Groups
are never collapsed behind a group-number or inclusion-count button.

Choose one marking mode at the top: **Keep**, **See less**, or **Split**. Tap any
visible OCR group to apply that mode; tapping it again clears its mark and returns
it to the normal appearance. Keep is green, See less is red, and Split is yellow.
The group text itself remains visible throughout. Filtered-language candidates
remain markable after expanding their section.

Language-filtered OCR candidates are not shown in the main text groups. They are
available in a collapsed **Filtered language** section immediately above
**Auto calibrate**. This keeps language-detector explanations out of the normal
group list while retaining an inspection and calibration path.

The per-app **Language filter sensitivity** slider controls how much ambiguous
target-language evidence can pass for that app; its global setting is the default
for apps without an override. Higher values admit more ambiguous text, while
explicit conflicting-language evidence remains filtered. The scale is a
sensitivity control, not a calibrated accuracy percentage. Auto calibrate can
use Keep and See less marks—including candidates from the filtered section—to
adjust this setting alongside text size and OCR confidence.

The slider maps to a heuristic evidence floor from 95% at strict (0) through
the previous 65% gate at balanced (50), down to 30% at most permissive (100).
These scores are classifier evidence, not calibrated probabilities.

**Split** marks a group whose visible lines should be separated. Auto calibrate
uses their actual line boxes and the same normalized-gap rule as reader text
grouping to raise the app's grouping aggressiveness until the lines separate.
At maximum aggressiveness, near-touching line boxes may still be separated when
OCR geometry overlaps slightly. At grouping values of 75 and above, independently
recognized sentences are sent as separate reader entries instead of being
recombined into one large parse. At 90% and above, every recognized line inside
one accessibility/OCR group is forced into its own reader entry and preview group.
The workbench also subdivides a composite feed line at explicit post separators
and common metadata boundaries, including content-type tags, `来自…` author labels,
and engagement counts. This makes those pieces independently selectable when an
accessibility node combines them with a post title. See less calibration saves an
app-scoped rule for a marked metadata role (or hash of an exact phrase), so the
same author/engagement field can be removed from later posts without raising the
global text-size threshold. The profile stores a digest instead of the marked
phrase. These rules affect only the selected app.

Sub-line pieces share their source line's OCR confidence and text-height evidence;
the workbench does not present those inherited values as per-word measurements.
If a source exposes neither a geometry boundary nor a recognized text separator,
the piece cannot be split automatically without inventing a boundary.

Mark groups as needed, then choose **Auto calibrate**. Keep and See less marks
can include candidates currently inside **Filtered language**; calibration
searches text height, OCR confidence, and language-filter sensitivity together.
Split marks search grouping aggressiveness using the live line boxes and supported
text sub-line boundaries. The
calibration applies independently solvable settings even when one mark cannot
be satisfied, clears the active language's local reader text and recent activity,
then shows a neutral summary of changed settings and unmatched marks. It requests
a fresh live OCR pass and verifies the result, with at most three additional
passes if the live sample changes. A composite accessibility line is splittable
when it contains sentence boundaries, explicit separators, or recognized feed
metadata; a genuinely indivisible line is reported as unmatched without blocking
other changes.

Calibration cannot override explicit conflicting-language evidence,
sensitive-input masking, app exclusions, or other privacy checks. Ambiguous
target-language evidence can be relaxed by the language sensitivity slider.
Confidence reported as unknown remains unknown and is not treated as zero.

Checklist selections are temporary and keyed by a short digest of the visible
group text. They are not persisted. Only the resulting per-app settings are
stored.

## App list query correction

Android can resolve launcher activities that are not marked `DEFAULT`. Querying
with `MATCH_DEFAULT_ONLY` excluded such apps from the picker. LinguaBridge now
queries the declared launcher intent without that flag. The picker stores stable
package IDs internally and displays the launcher's friendly label and icon.

## Split screen

On Android versions that support it, the capture service requests a
window-specific screenshot (`takeScreenshotOfWindow`) for the selected source
window. This limits recognition to that window and keeps OCR coordinates mapped
to its bounds. Accessibility text is also rejected when it is covered by a higher
window such as the floating tuning panel, or clipped by a scrollable viewport.
When the source is no longer visible, the live preview is cleared instead of
retaining stale text from the last visible frame. Split-screen behavior still depends on Android version, OEM window
management, and whether the source app remains visible alongside LinguaBridge.
Validate the live preview on each target device and layout; window-capture
availability alone does not guarantee every split-screen arrangement.

## Verification

Validated on the development host with:

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug --console=plain
```

The latest run passed 116 Android app tests and built the debug APK. The APK was
installed over the existing development installation without clearing
application data. Automated tests cover profile persistence, learned text rules,
occlusion and scroll clipping, language sensitivity, group marking, split
calibration, reader delivery and capture policy. On-device inspection confirmed
that the preview clears when Rednote is no longer visible. The exact floating or
split-screen layout should still be checked while both apps are visible because
window geometry and accessibility clipping vary by device.

The workbench does not change the OCR model or add new capture permissions. App
profiles control minimum OCR text height, confidence, language sensitivity,
grouping and scan responsiveness. The preview is not a guaranteed proof of
Migaku parsing; it reports local capture/filter evidence only.
