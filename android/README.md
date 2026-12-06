# Playing nv-rs on Android

**[Download the Android preview APK](https://github.com/LuMarans30/nv-rs/releases).** Choose `nv-rs-android-arm64-v8a.apk` from an Android preview release. You need a 64-bit ARM device running Android 8.0 (API 26) or newer, your own extracted PC installation of **Fallout: New Vegas**, and a **controller** for gameplay.

## First launch

| Folder | Example | How nv-rs uses it |
| --- | --- | --- |
| Game installation | `Download/Fallout New Vegas/` | Copies the game into app-private storage. The source stays untouched. |
| Player data | `Documents/nv-rs/` | Reads and writes saves and settings **directly here**. This folder survives uninstall. |

1. Install the APK and open **nv-rs -> Settings -> Game files -> Import game folder**. In the system picker, choose the installation folder containing `FalloutNV.exe`, `Fallout_default.ini`, and `Data/`. Confirm "Use this folder". The importer copies the whole `Data/` tree, the EXE, the default INI, and `high.ini` if present.
2. Let the import finish. You can leave Settings or switch apps and return to "Game files" to view progress. Keep enough free internal storage for the whole incoming copy, even when replacing an older import. Changes to the source won't appear in the game until you import again.
3. In **Settings -> Player data -> Choose folder**, create or select a dedicated local folder such as `Documents/nv-rs` and grant access.
4. You can now launch the game via **Home -> Play**. If Play is disabled, check that the import finished and that "Player data" shows a selected folder.

## Controls and drivers

- **Controller:** Connect a controller through Android to use the game's Xbox-style controls. A DualShock 4 has been tested via Bluetooth with both sticks, buttons, and rumble.
- **GPU driver:** Stock uses the phone's system Vulkan driver. On a 64-bit Adreno device with KGSL running **Android 9 or newer**, you can try a trusted Turnip ADPKG ZIP: **Settings -> GPU driver -> Import ZIP**, then **Choose driver**. If a custom driver starts but never confirms its first frame, the next launch uses stock.

## Typing in the game

The Android keyboard opens automatically for the player-name prompt and other prompts that use the game's text-edit menu, including JIP LN NVSE text prompts. Edit the text and tap **OK** to submit it. For single-line prompts you can also press the keyboard's **Done** key. If you hide the keyboard, tap the text field to bring it back.

## Using the console

There’s no console button on the HUD. Double-tap near the **top center** of the game screen, a little below the edge, to open the console and Android keyboard. With the Android cursor, double-click in the same spot. You can do this during gameplay or from the pause menu.

1. Type or paste one command (up to 99 printable ASCII characters).
2. Tap **Run** or press the keyboard’s action key. The keyboard hides so you can read the game’s output.
3. Tap the command field to enter another command, or tap **Close** to exit the console.

To disable the gesture, set `bAllowConsole=0` under `[Interface]` in your player data’s `Fallout.ini`, then relaunch the game.

## Player data

Use **Settings -> Player data -> Open in Files** to find your profile.

- **`Documents/nv-rs/`** (or the player data folder you chose)
  - **`Saves/`:** `.fos` saves and matching `.nvse` companion files
  - **`Fallout.ini`:** main game configuration
  - **`FalloutPrefs.ini`:** display and user preferences
  - **`nv-rs mod files/`:** files written by mods during play, such as settings. Not a mod installation folder.

## Reporting a problem

Include the preview tag or commit from the release page, device model/GPU, Android version, stock or custom driver (with version), and the steps that reproduce it. For stutter, note whether it happens the first time through a scene or again on a second visit. If you have `adb`, start this before tapping "Play" and include the relevant lines:

```sh
adb logcat -v time -s nv-rs RustStdoutStderr AndroidRuntime
```

## Building and checking the port

From the repository root on Linux, use the [release workflow](../.github/workflows/android-release.yml) as the reference: JDK 21, Gradle 8.13, Android SDK platform 36, Build Tools 35.0.0, NDK 27.0.12077973, CMake, and Ninja. Set `ANDROID_HOME` to your SDK. The first build fetches pinned driver loader sources, not a driver.

```sh
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.0.12077973"
rustup toolchain install                 # reads rust-toolchain.toml
rustup target add aarch64-linux-android
cargo install cargo-ndk --version 4.1.2 --locked
gradle -p android/app assembleDebug
# Install on a connected device (subject to the signing rule above):
adb install -r android/app/build/outputs/apk/debug/nv-rs-android-debug.apk
```

For checks without an NDK or phone, install the Rust target as above and run:

```sh
cargo test --locked -p nv-android -p nv-android-settings
cargo check --locked --target aarch64-linux-android --workspace
```

The [Android check workflow](../.github/workflows/android.yml) also runs the Java host tests for game import, player data migration, profile locking, and driver archives.

### Publishing previews with a stable signing key

Git pushes to `feat/android-port` on `LuMarans30/nv-rs` publish a prerelease; the APK and licence notices are also Actions artifacts for 14 days. Without signing secrets, the workflow creates a disposable key for that build. For in-place updates, create a dedicated key **once**, in a private directory outside the checkout, and keep using it:

```sh
keytool -genkeypair -storetype PKCS12 -keystore nv-rs-android.p12 \
  -alias nv-rs-android -keyalg RSA -keysize 2048 -validity 10000 -dname 'CN=nv-rs Android'
base64 < nv-rs-android.p12 | tr -d '\n' | gh secret set ANDROID_KEYSTORE_BASE64 --repo LuMarans30/nv-rs
gh secret set ANDROID_KEYSTORE_PASSWORD --repo LuMarans30/nv-rs
```

Enter the keystore password at the secret prompt. Back up the keystore and password securely; do not commit either. Switching from a disposable or local debug key still requires a one-time uninstall.
