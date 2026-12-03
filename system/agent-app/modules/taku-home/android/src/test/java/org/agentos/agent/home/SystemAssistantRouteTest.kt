package org.agentos.agent.home

import org.agentos.agent.home.assistant.SystemAssistantEntry
import org.agentos.agent.home.assistant.SystemAssistantEntry.Route
import org.agentos.agent.home.assistant.allowsHomeAssistantCall
import org.agentos.agent.home.assistant.menuHoldCanOpen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemAssistantRouteTest {
  @Test fun quickstepAndAppsWithTakuControlCanDeliverGestures() {
    assertTrue(allowsHomeAssistantCall("gesture/event", { true }, { false }))
    assertTrue(allowsHomeAssistantCall("gesture/event", { false }, { true }))
    assertFalse(allowsHomeAssistantCall("gesture/event", { false }, { false }))
    assertFalse(allowsHomeAssistantCall("assistant/get", { true }, { false }))
    assertTrue(allowsHomeAssistantCall("assistant/get", { false }, { true }))
  }

  @Test fun menuHoldDoesNotRequireInvocationAuthorization() {
    assertTrue(menuHoldCanOpen(held = true, locked = false))
    assertFalse(menuHoldCanOpen(held = false, locked = false))
    assertFalse(menuHoldCanOpen(held = true, locked = true))
  }

  @Test fun powerKeyStartsLiveWithoutAnOverlay() {
    // Long-press power / invocation_type 6 carries no navigation-handle trigger.
    val route = SystemAssistantEntry.routeFor(null, 6)
    assertEquals(Route.PowerLive, route)
    assertEquals("live", route.mode)
    assertFalse("hardware entry is not a held gesture", route.navGesture)
    assertEquals(Route.PowerLive, SystemAssistantEntry.routeFor("", 6))
    assertEquals(Route.Hardware, SystemAssistantEntry.routeFor(null))
    assertEquals(Route.Hardware, SystemAssistantEntry.routeFor("unknown_trigger", 6))
  }

  @Test fun navigationHandleGesturesKeepTheirModes() {
    val hold = SystemAssistantEntry.routeFor("nav_handle_long_press")
    assertEquals(Route.NavHold, hold)
    assertEquals("voice", hold.mode)
    assertTrue(hold.navGesture)
    val tap = SystemAssistantEntry.routeFor("nav_handle_double_tap")
    assertEquals(Route.NavDoubleTap, tap)
    assertEquals("text", tap.mode)
    assertTrue(tap.navGesture)
  }

  @Test fun explicitNavigationGesturesTakePrecedenceOverInvocationType() {
    val power = SystemAssistantEntry.POWER_BUTTON_LONG_PRESS
    assertEquals(Route.NavHold, SystemAssistantEntry.routeFor("nav_handle_long_press", power))
    assertEquals(Route.NavDoubleTap, SystemAssistantEntry.routeFor("nav_handle_double_tap", power))
    assertEquals(Route.Hardware, SystemAssistantEntry.routeFor(null, -1))
    assertEquals(Route.Hardware, SystemAssistantEntry.routeFor(null, 0))
  }
}
