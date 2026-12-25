package com.syzygy.services

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

class VersionTest {
    @Test
    fun `manifest and build file both say 3_5_0`() {
        assertTrue("\nversion: 3.5.0\n" in File("syzygy.yml").readText())
        assertTrue("val syzygyVersion = \"3.5.0\"" in File("build.gradle.kts").readText())
    }
}
