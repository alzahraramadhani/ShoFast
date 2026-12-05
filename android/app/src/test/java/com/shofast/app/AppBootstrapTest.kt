package com.shofast.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppBootstrapTest {

    @Test
    fun buildConfigHasExpectedApplicationId() {
        assertEquals("com.shofast.app", BuildConfig.APPLICATION_ID)
        assertTrue(BuildConfig.VERSION_NAME.isNotBlank())
    }
}
