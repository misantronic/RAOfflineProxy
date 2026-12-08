package com.retroarch

import android.app.Activity
import android.os.Bundle

// Android 11 lets only the owning app create its folder under Android/data.
class CreateFilesDirActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        getExternalFilesDir(null)
        finish()
    }
}
