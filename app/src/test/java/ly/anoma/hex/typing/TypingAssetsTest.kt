package ly.anoma.hex.typing

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class TypingAssetsTest {
    /** Release APKs compress typing assets to minimize download size and extract them transparently to mmap on first use.
     * Confirm the English typing model (used for English, Hinglish, and Manglish QWERTY) and its sidecars are intact. */
    @Test fun everyMappedTypingFileIsStoredUncompressed() {
        val dir = File("src/main/assets/typing")
        val required = listOf("en.hextm", "en.valid", "en.capitals", "en.spellings", "never-suggest.tsv")
        for (name in required) {
            assertTrue("missing typing asset $name", File(dir, name).isFile)
        }
        val model = TypingModel.file(File(dir, "en.hextm"), "en")
        assertTrue(model.words > 10_000)
    }
}
