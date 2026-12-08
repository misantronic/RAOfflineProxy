package com.retroarch

import android.app.Activity
import android.os.Bundle
import android.util.Log

// Android 11 lets only the owning app create its folder under Android/data.
class CreateFilesDirActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i("E2eStubEmulator", "files dir=${getExternalFilesDir(null)}")
        finish()
    }
}
