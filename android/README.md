# Android previews

Every push to `feat/android-port` on `LuMarans30/nv-rs` builds a signed APK and publishes a
[prerelease on the fork](https://github.com/LuMarans30/nv-rs/releases). Download
`nv-rs-android-arm64-v8a.apk` for a 64-bit ARM device running Android 8.0 or newer.
The APK does not include Fallout: New Vegas game files or GPU drivers. The APK and licence
notices are also available as artifacts on the corresponding Actions run for 14 days.

## Import your game on the phone

1. Put your extracted Fallout: New Vegas installation in a folder the Android file
   picker can open, for example `Download/Fallout New Vegas`.
2. In nv-rs, open **Settings → Game files** and tap **Import game folder**. Select the
   installation folder itself, not its `Data` subfolder, then tap **Use this folder**.
3. nv-rs copies `Data/`, `FalloutNV.exe`, and `Fallout_default.ini` into the app’s
   private storage. You can leave Settings or switch to another app while it copies.
   Return to nv-rs Home and tap **Play** when it finishes.

The app checks available space before copying and shows a progress bar with the MB copied.
If the folder picker doesn't report all file sizes, the app still shows MB copied, but no
percentage. The phone needs room for a second copy of the game files, even when replacing
an existing import. The source folder stays untouched, and your saves and INI files are kept.
You don’t need `adb`.

## Signing for in-place updates

Without signing secrets, each build gets a disposable key. Android will not install that APK
as an update to a build signed with a different key. Back up your app data before uninstalling.

For in-place updates, create a dedicated PKCS#12 keystore **outside the checkout** and keep
using the same key. Run the following in a private directory:

```sh
keytool -genkeypair -storetype PKCS12 -keystore nv-rs-android.p12 \
  -alias nv-rs-android -keyalg RSA -keysize 2048 -validity 10000 -dname 'CN=nv-rs Android'
base64 < nv-rs-android.p12 | tr -d '\n' | gh secret set ANDROID_KEYSTORE_BASE64 --repo LuMarans30/nv-rs
gh secret set ANDROID_KEYSTORE_PASSWORD --repo LuMarans30/nv-rs
```

Enter the keystore password for `ANDROID_KEYSTORE_PASSWORD`. Back up the keystore and its
password securely; do not commit either. The next push will use this key. Switching from a
preview or local debug key still requires a one-time uninstall.
