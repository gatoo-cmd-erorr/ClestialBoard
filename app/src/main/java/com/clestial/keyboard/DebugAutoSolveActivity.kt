package com.clestial.keyboard

import android.app.Activity
import android.os.Bundle
import android.widget.Toast
import com.clestial.keyboard.autoanswer.AutoScannerService

/**
 * Invisible Activity that triggers Auto-Solve from within the app process,
 * then immediately finishes.  Launch with:
 *   adb shell am start -n com.clestial.keyboard/.DebugAutoSolveActivity
 */
class DebugAutoSolveActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val service = AutoScannerService.instance
        if (service != null) {
            service.startAutoSolveLoop()
            Toast.makeText(this, "Auto-Solve started!", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "AutoScannerService not running", Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}
