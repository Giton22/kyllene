package dev.hermeskotlin.desktop

import java.awt.Toolkit

/**
 * The X11 window class (WM_CLASS) Kyllene's windows carry in the Flatpak: its app ID, which is also the name of its
 * desktop entry, so docks, task switchers and shells find the entry and show its icon. AWT would otherwise name them
 * after the main class (dev-hermeskotlin-desktop-MainKt), which no entry claims. Null keeps AWT's name: outside a
 * Flatpak there's no ID to use.
 */
internal fun x11WindowClass(flatpakId: String?, inFlatpak: Boolean): String? =
    if (inFlatpak) flatpakId?.trim()?.takeIf { it.isNotEmpty() } else null

/**
 * Gives the windows opened after this the class [name]; only X11 has one. AWT keeps it in a private field that its
 * toolkit fills as it starts, so the toolkit starts first and the field is set after. The build opens `sun.awt.X11` to
 * the app for this.
 */
internal fun useX11WindowClass(name: String?) {
    if (name == null) return
    runCatching {
        val toolkit = Toolkit.getDefaultToolkit()
        if (toolkit.javaClass.name != X11_TOOLKIT) return
        toolkit.javaClass.getDeclaredField(APP_CLASS_FIELD).apply { isAccessible = true }.set(null, name)
    }.onFailure { System.err.println("Kyllene: couldn't set the window class to $name: $it") }
}

internal const val X11_TOOLKIT = "sun.awt.X11.XToolkit"
internal const val APP_CLASS_FIELD = "awtAppClassName"
