package com.victorpolitakis.pesto.accessibility

import android.text.InputType
import android.view.inputmethod.EditorInfo
import com.victorpolitakis.pesto.dictation.FieldRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusTrackerTest {
    @Test
    fun `fieldFromEditorInfo builds allowed text FieldState including multiline flag`() {
        val state = FocusTracker.fieldFromEditorInfo(
            packageName = "com.example.chat",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            imeOptions = EditorInfo.IME_ACTION_SEND,
            hint = "Message",
        )
        assertNotNull(state)
        assertEquals("com.example.chat", state!!.packageName)
        assertFalse(state.isPassword)
        assertTrue(state.isMultiLine)
        assertNull(FieldRules.hiddenReason(state, keyboardVisible = true, dictating = false))
    }

    @Test
    fun `fieldFromEditorInfo returns null for TYPE_NULL or blank package`() {
        assertNull(FocusTracker.fieldFromEditorInfo("com.example.chat", InputType.TYPE_NULL, 0, null))
        assertNull(FocusTracker.fieldFromEditorInfo(null, InputType.TYPE_CLASS_TEXT, 0, null))
        assertNull(FocusTracker.fieldFromEditorInfo("", InputType.TYPE_CLASS_TEXT, 0, null))
    }

    @Test
    fun `fieldFromEditorInfo marks all password variations as password and FieldRules hides them`() {
        val passwordTypes = listOf(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
        )
        for (type in passwordTypes) {
            val state = FocusTracker.fieldFromEditorInfo("com.example.login", type, 0, "Password")
            assertNotNull(state)
            assertTrue("Expected isPassword=true for inputType=$type", state!!.isPassword)
            assertEquals("password", FieldRules.hiddenReason(state, keyboardVisible = true, dictating = false))
        }
    }

    @Test
    fun `fieldFromEditorInfo preserves disallowed classes so FieldRules hides them`() {
        val disallowed = mapOf(
            InputType.TYPE_CLASS_NUMBER to "field_type=number",
            InputType.TYPE_CLASS_PHONE to "field_type=phone",
            InputType.TYPE_CLASS_DATETIME to "field_type=datetime",
        )
        for ((type, reason) in disallowed) {
            val state = FocusTracker.fieldFromEditorInfo("com.example.form", type, 0, null)
            assertNotNull(state)
            assertEquals(reason, FieldRules.hiddenReason(state!!, keyboardVisible = true, dictating = false))
        }
    }
}
