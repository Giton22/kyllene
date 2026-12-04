package dev.hermeskotlin.desktop

import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LinuxWindowClassTest {
    @Test fun theFlatpakNamesItsWindowsAfterItsDesktopEntry() {
        assertEquals("app.kyllene.Kyllene", x11WindowClass("app.kyllene.Kyllene"))
        assertEquals("app.kyllene.Kyllene.Devel", x11WindowClass("app.kyllene.Kyllene.Devel"))
    }

    @Test fun outsideAFlatpakAwtKeepsItsName() {
        for (id in listOf(null, "", "  ")) assertNull(x11WindowClass(id), "'$id'")
    }

    /** The private field the class is set in, as the JDK the app runs on has it; it's renamed or made final, the fix stops working. */
    @Test fun theJdkStillKeepsTheClassInThatField() {
        if (System.getProperty("os.name") != "Linux") return
        val toolkit = Class.forName(X11_TOOLKIT, false, ClassLoader.getPlatformClassLoader())
        val field = toolkit.getDeclaredField(APP_CLASS_FIELD)
        assertEquals(String::class.java, field.type)
        assertTrue(Modifier.isStatic(field.modifiers))
        assertFalse(Modifier.isFinal(field.modifiers))
    }
}
