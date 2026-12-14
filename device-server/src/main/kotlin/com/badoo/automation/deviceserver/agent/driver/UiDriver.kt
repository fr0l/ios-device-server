package com.badoo.automation.deviceserver.agent.driver

import java.time.Duration

/** In-simulator UI driver behind every interaction call; each call returns once the driver finished. */
interface UiDriver {
    fun tree(): UiElement
    fun tap(point: Point, duration: Duration = Duration.ZERO)
    fun drag(from: Point, to: Point, duration: Duration)
    fun typeText(text: String)
    fun clearText()
    fun pressHome()
}
