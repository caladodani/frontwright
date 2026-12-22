package io.cwmobile.data

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DataRootTest {

    @Test
    fun unsetRootIsInvalid() {
        val root = DataRoot(null)
        assertFalse(root.isValid)
        assertEquals(DataRoot.REQUIRED_DIRS, root.missingDirs())
    }

    @Test
    fun nonexistentRootIsInvalid() {
        assertFalse(DataRoot(File("does/not/exist/anywhere")).isValid)
    }

    @Test
    fun installRootIsValidWhenPresent() {
        val root = DataRoot.fromSystemProperty()
        assumeTrue(root.dir?.isDirectory == true, "Game install not present; skipping")
        assertTrue(root.isValid, "missing: ${root.missingDirs()}")
        assertTrue(root.file("map/definition.csv").isFile)
    }
}
