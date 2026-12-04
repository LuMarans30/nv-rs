package org.nvrs.android;

import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;

/** Android chooses the route for AAudio's default USAGE_MEDIA stream. Never change it globally. */
final class MediaOutput {
    private static final AudioAttributes MEDIA = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).build();

    static String describe(AudioManager audio) {
        if (audio == null) return "Android audio service unavailable.";
        StringBuilder text = new StringBuilder();
        if (Build.VERSION.SDK_INT >= 33) {
            text.append("Android media output: ");
            String separator = "";
            for (AudioDeviceInfo device : audio.getAudioDevicesForAttributes(MEDIA)) {
                text.append(separator).append(name(device));
                separator = ", ";
            }
            if (separator.isEmpty()) text.append("not reported");
        } else {
            text.append("Check the current output in Android’s media controls.");
        }
        text.append("\nMedia volume: ").append(audio.getStreamVolume(AudioManager.STREAM_MUSIC))
                .append('/').append(audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        if (audio.isStreamMute(AudioManager.STREAM_MUSIC)) text.append(" (muted)");
        return text.toString();
    }

    private static CharSequence name(AudioDeviceInfo device) {
        switch (device.getType()) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "Phone speaker";
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE: return "Phone earpiece";
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
            case AudioDeviceInfo.TYPE_BLE_HEADSET:
            case AudioDeviceInfo.TYPE_BLE_SPEAKER:
            case AudioDeviceInfo.TYPE_HEARING_AID:
                return "Bluetooth (" + device.getProductName() + ")";
            default: return device.getProductName();
        }
    }
}
