package app.tapswoop.android

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager

/**
 * Hardware capability checks for devices that ship without an optional
 * camera or microphone. Both are declared `required="false"` in the manifest
 * so Play can deliver the app to tablets, Chromebooks and camera-less budget
 * phones; runtime code must never assume the hardware exists.
 */
internal object DeviceCapabilities {

    /** True only when the device advertises a camera and Camera2 has an id. */
    fun hasCamera(context: Context): Boolean {
        val packageManager = context.packageManager
        // FEATURE_CAMERA_ANY covers front-only cameras and ChromeOS devices;
        // FEATURE_CAMERA alone means a rear camera and would miss them.
        val advertised = runCatching {
            packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
        }.getOrDefault(false)
        if (!advertised) return false
        val manager = runCatching {
            context.getSystemService(CameraManager::class.java)
        }.getOrNull() ?: return true
        val ids = runCatching { manager.cameraIdList }.getOrNull() ?: return true
        return ids.isNotEmpty()
    }

    fun hasMicrophone(context: Context): Boolean = runCatching {
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)
    }.getOrDefault(false)
}
