package app.migaku.bridge.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TesseractModelFilePolicyTest {
    @Test fun onlyAcceptsNamedTesseractTraineddataFiles() {
        assertEquals("fra", TesseractModelFilePolicy.languageCode("fra.traineddata"))
        assertEquals("chi_tra", TesseractModelFilePolicy.languageCode("/picked/files/CHI_TRA.TRAINEDDATA"))
        assertNull(TesseractModelFilePolicy.languageCode("model.tflite"))
        assertNull(TesseractModelFilePolicy.languageCode("model.onnx"))
        assertNull(TesseractModelFilePolicy.languageCode("fra.traineddata.gz"))
        assertNull(TesseractModelFilePolicy.languageCode("../bad-name.traineddata"))
    }

    @Test fun enforcesBoundedNonemptyImports() {
        assertEquals(
            TesseractModelImportResult.Reason.EMPTY_FILE,
            TesseractModelFilePolicy.validateSize(0L),
        )
        assertNull(TesseractModelFilePolicy.validateSize(1L))
        assertNull(TesseractModelFilePolicy.validateSize(TesseractModelFilePolicy.MAX_MODEL_BYTES))
        assertEquals(
            TesseractModelImportResult.Reason.TOO_LARGE,
            TesseractModelFilePolicy.validateSize(TesseractModelFilePolicy.MAX_MODEL_BYTES + 1L),
        )
    }
}
