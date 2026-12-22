package dev.hermeskotlin.ui.sessions

import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.settings.withSidebarPage
import dev.hermeskotlin.ui.SidebarPage
import kotlin.test.Test
import kotlin.test.assertEquals

class NavPagesTest {

    private val phonePages = listOf(
        SidebarPage.Inbox,
        SidebarPage.Scheduled,
        SidebarPage.Insights,
        SidebarPage.SubscriptionUsage,
        SidebarPage.Capabilities,
        SidebarPage.Plugins,
        SidebarPage.Config,
        SidebarPage.Archived,
    )

    @Test
    fun subscriptionUsageCanBeHidden() {
        val hidden = AppSettings().withSidebarPage(SidebarPage.SubscriptionUsage.name, shown = false)
        kotlin.test.assertFalse(SidebarPage.SubscriptionUsage in shownNavPages(hidden, desktop = false))
    }

    @Test
    fun byDefaultEveryPageHasItsButtonAsBefore() {
        assertEquals(phonePages, shownNavPages(AppSettings(), desktop = false))
        // Before the settings are read, the sidebar doesn't flash without them.
        assertEquals(phonePages, shownNavPages(null, desktop = false))
    }

    @Test
    fun desktopWithoutPushHasNoInbox() {
        assertEquals(phonePages - SidebarPage.Inbox, shownNavPages(AppSettings(), desktop = true))
        assertEquals(phonePages - SidebarPage.Inbox, navPages(desktop = true))
    }

    @Test
    fun desktopWithGatewayInboxShowsInboxWithoutPush() {
        assertEquals(phonePages, navPages(desktop = true, gatewayInbox = true))
        assertEquals(phonePages, shownNavPages(AppSettings(), desktop = true, gatewayInbox = true))
        val hidden = AppSettings().withSidebarPage(SidebarPage.Inbox.name, shown = false)
        assertEquals(phonePages - SidebarPage.Inbox, shownNavPages(hidden, desktop = true, gatewayInbox = true))
    }

    @Test
    fun desktopWithPushShowsInboxAndHonoursTheHiddenPreference() {
        assertEquals(phonePages, navPages(desktop = true, pushAvailable = true))
        assertEquals(phonePages, shownNavPages(AppSettings(), desktop = true, pushAvailable = true))
        val hidden = AppSettings().withSidebarPage(SidebarPage.Inbox.name, shown = false)
        assertEquals(phonePages - SidebarPage.Inbox, shownNavPages(hidden, desktop = true, pushAvailable = true))
    }

    @Test
    fun theWholeSectionOffLeavesNoButtons() {
        assertEquals(emptyList(), shownNavPages(AppSettings(sidebarNav = false), desktop = false))
        assertEquals(emptyList(), shownNavPages(AppSettings(sidebarNav = false), desktop = true))
    }

    @Test
    fun hiddenPagesGoAndTheRestKeepTheirOrder() {
        val settings = AppSettings()
            .withSidebarPage(SidebarPage.Inbox.name, shown = false)
            .withSidebarPage(SidebarPage.Config.name, shown = false)
        assertEquals(
            listOf(SidebarPage.Scheduled, SidebarPage.Insights, SidebarPage.SubscriptionUsage, SidebarPage.Capabilities, SidebarPage.Plugins, SidebarPage.Archived),
            shownNavPages(settings, desktop = false),
        )
        // Back on, the section has them as they were left.
        assertEquals(shownNavPages(settings, desktop = false), shownNavPages(settings.copy(sidebarNav = false).copy(sidebarNav = true), desktop = false))
    }

    @Test
    fun aNameThisVersionDoesNotKnowChangesNothing() {
        // A page an older or newer version hid, under a name this one has no page for.
        assertEquals(phonePages, shownNavPages(AppSettings(sidebarNavHidden = listOf("Gallery")), desktop = false))
    }
}
