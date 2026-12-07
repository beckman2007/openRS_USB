package com.openrs.mscansnoop

/** One thing for the driver to do while the app watches. Steps come in on/off pairs so each finding is seen twice. */
data class Step(val group: String, val title: String, val how: String)

object GuidedSteps {
    const val CALIBRATE_SECONDS = 20

    val ALL: List<Step> = listOf(
        // Doors and locks
        Step("Doors", "Lock the doors", "Press lock on the door switch or the key fob."),
        Step("Doors", "Unlock the doors", "Press unlock."),
        Step("Doors", "Open the driver's door", "Open it and leave it open."),
        Step("Doors", "Close the driver's door", "Close it."),
        Step("Doors", "Open the passenger door", "Open it and leave it open."),
        Step("Doors", "Close the passenger door", "Close it."),
        Step("Doors", "Open the hatch", "Open the rear hatch."),
        Step("Doors", "Close the hatch", "Close it."),
        Step("Doors", "Driver window down", "Hold the switch down for about one second."),
        Step("Doors", "Driver window up", "Hold the switch up until it closes."),
        // Lights
        Step("Lights", "Headlights on", "Turn the light switch to headlights."),
        Step("Lights", "Headlights off", "Turn it back to off or auto."),
        Step("Lights", "Flash the high beams", "Pull the stalk toward you once."),
        Step("Lights", "Left turn signal on", "Signal left and leave it on."),
        Step("Lights", "Left turn signal off", "Cancel it."),
        Step("Lights", "Right turn signal on", "Signal right and leave it on."),
        Step("Lights", "Right turn signal off", "Cancel it."),
        Step("Lights", "Hazards on", "Press the hazard button."),
        Step("Lights", "Hazards off", "Press it again."),
        Step("Lights", "Dash dimmer up", "Roll the dimmer wheel up a few clicks."),
        Step("Lights", "Dash dimmer down", "Roll it back down."),
        Step("Lights", "Dome light on", "Press the overhead light button."),
        Step("Lights", "Dome light off", "Press it again."),
        // Wipers
        Step("Wipers", "Single front wipe", "Flick the wiper stalk for one wipe."),
        Step("Wipers", "Front wipers on", "Turn the wipers on (intermittent) and leave them."),
        Step("Wipers", "Front wipers off", "Turn them off."),
        Step("Wipers", "Rear wiper on", "Turn the rear wiper on."),
        Step("Wipers", "Rear wiper off", "Turn it off."),
        // Climate
        Step("Climate", "Temperature up", "Raise the temperature 2 steps."),
        Step("Climate", "Temperature down", "Lower it 2 steps."),
        Step("Climate", "Fan faster", "Raise the fan speed 2 steps."),
        Step("Climate", "Fan slower", "Lower it 2 steps."),
        Step("Climate", "A/C on", "Press the A/C button so it turns on."),
        Step("Climate", "A/C off", "Press it again."),
        Step("Climate", "Rear defrost on", "Press the rear defrost button."),
        Step("Climate", "Rear defrost off", "Press it again."),
        Step("Climate", "Recirculation toggle", "Press the recirculation button once."),
        // Steering wheel and cabin
        Step("Wheel", "Volume up", "Press volume up on the steering wheel twice."),
        Step("Wheel", "Volume down", "Press volume down twice."),
        Step("Wheel", "Next track", "Press the next-track / seek button."),
        Step("Wheel", "Voice button", "Press the voice button once (press it again to cancel)."),
        Step("Wheel", "Cluster OK / arrows", "Press the arrow buttons and OK by the cluster."),
        Step("Cabin", "Driver seatbelt on", "Buckle the driver's belt."),
        Step("Cabin", "Driver seatbelt off", "Unbuckle it."),
        Step("Cabin", "Handbrake down", "Release the handbrake (car in gear or wheels chocked)."),
        Step("Cabin", "Handbrake up", "Pull it back up."),
        Step("Cabin", "Brake pedal", "Press and hold the brake pedal."),
        Step("Cabin", "Reverse gear", "Clutch in, select reverse, engine OFF."),
        Step("Cabin", "Out of reverse", "Back to neutral."),
        Step("Cabin", "Horn", "A short tap on the horn."),
    )
}
