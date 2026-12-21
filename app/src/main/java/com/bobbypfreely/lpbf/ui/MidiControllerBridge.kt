package com.bobbypfreely.lpbf.ui

import com.bobbypfreely.lpbf.midi.LedEchoGuard
import com.bobbypfreely.lpbf.midi.controller.MidiController

/** Wraps the ported MidiController so a real, physically-connected Launchpad drives the … */
class MidiControllerBridge(private val listener: PadInputListener) : MidiController() {

	override fun onAttach() {}
	override fun onDetach() {}

	override fun onPadTouch(x: Int, y: Int, upDown: Boolean, velocity: Int) {
		if (upDown && LedEchoGuard.isEcho(x, y)) return
		if (upDown) listener.onPadDown(x, y) else listener.onPadUp(x, y)
	}

	override fun onFunctionKeyTouch(f: Int, upDown: Boolean) {
		listener.onFunctionKeyTouch(f, upDown)
	}
	override fun onChainTouch(c: Int, upDown: Boolean) {
		listener.onChainTouch(c, upDown)
	}
	override fun onUnknownEvent(cmd: Int, sig: Int, note: Int, velocity: Int) {}
}
