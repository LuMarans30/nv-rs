# Playing nv-rs on Android

**[Download the Android preview APK](https://github.com/LuMarans30/nv-rs/releases)**: choose `nv-rs-android-arm64-v8a.apk` from an Android preview release.

You'll need:

- A 64-bit ARM device running Android 8.0 (API 26) or newer
- Your own extracted PC installation of **Fallout: New Vegas**

To update, install the newer preview APK without uninstalling. Previews published before `2026-12-09` kept copies in app storage (`game/`, `folder mods/`, `modgame/`), and upgrading to this release deletes them when Home opens or before Play, freeing that space.

## First launch

nv-rs reads the game and your mods **in place**: nothing is copied into app storage, and no extra internal storage is needed.

1. Install the APK, then open **Settings → Game files → Choose folder**. Pick the installation folder containing `FalloutNV.exe`, `Fallout_default.ini`, and `Data/`, and confirm "Use this folder".
2. In **Settings → Player data → Choose folder**, create or select a dedicated local folder such as `Documents/nv-rs`. Saves, settings, and mods live here, and the folder survives uninstall.
3. Tap **Home → Play**.

Both folders must stay available to nv-rs: if one is moved or its access grant is revoked, Play asks you to choose it again in Settings.

The game needs seekable local storage (`FalloutNV.exe`, the `.bsa` archives, and plugins are opened with positional reads), so folders from cloud or virtual document providers are refused with a message before the game starts.

## Touch controls

With no physical controller connected, the on-screen controls act as an Xbox controller. Connect a controller to hide them; disconnect it to bring them back.

- **Move:** touch and drag in the lower left. The stick centres where your thumb lands.
- **Look:** swipe across the right half, starting outside a button. Stop moving your thumb to stop turning.
- **Menus:** tap items directly or use the D-pad and buttons. Both sticks have fixed positions here so you can also navigate the map. The two icons at the top are Back and Start.

You can move, look and hold buttons at the same time. Slide across the D-pad to change direction without lifting.

## Mods

**Mod Manager → Open in Files** takes you straight to `mods/`, which is created when you choose your Player data folder. Put one folder per mod there. Both layouts work:

- `mods/My Mod/MyMod.esp`
- `mods/My Mod/Data/MyMod.esp`. If a mod contains a `Data/` folder, only its contents are used

You can also tap **Add mod** to unpack a local ZIP or 7z into `mods/`. Archives that need an installer with choices or scripts aren't supported.

Enabled mods are layered over the base game. Two kinds of order matter:

- **File priority** follows the Mod Manager list: lower enabled mods override matching files above them. Drag a mod's handle (or tap its name for move actions) to reorder. The order is saved in `mods/.nv-rs-order`.
- **Plugin load order** uses the `.esm`/`.esp` files' modification times, not the Mod Manager list. **Add mod** doesn't preserve archive timestamps. If a mod needs specific plugin timestamps, extract it with a tool that preserves them and put the folder in `mods/`.

## Updating files

Settings and Mod Manager have **Open in Files** shortcuts that jump straight to the relevant folder. Most changes are read on the next Play.

To keep launches fast, Play reuses an index that watches:

- The installation's top level (the exe, the INIs, `Data/` itself)
- The top level of `Data/`, where the plugins are
- The `mods/` folder, plus each enabled mod's folder and its `Data/`

A file added, removed, or replaced at those levels, or any change made in Mod Manager, re-indexes on the next Play (can take a few seconds for a large modpack).

A change deeper inside an existing folder (for example `Data/textures/fx/new.dds`) is picked up the next time one of the watched levels changes. **Settings → Maintenance → Re-scan game files** and **Re-scan mods** force that folder to be read again in full, whatever changed.

## Controls and GPU drivers

- **Controller:** connect one through Android to use the game's Xbox-style controls. A DualShock 4 has been tested over Bluetooth.
- **GPU driver:** by default nv-rs uses the phone's system Vulkan driver. On a 64-bit Adreno device with KGSL running **Android 9 or newer**, you can try a trusted Turnip ADPKG ZIP: **Settings → GPU driver → Import ZIP**, then **Choose driver**. If a custom driver starts but never confirms its first frame, the next launch falls back to stock.

## Typing and the console

The Android keyboard opens automatically for the player-name prompt and other text-edit menus, including JIP LN NVSE text prompts. Edit the text and tap **OK** to submit; for single-line prompts the keyboard's **Done** key works too. If you hide the keyboard, tap the text field to bring it back.

To bring up the console and keyboard, double-tap near the **top center** of the screen, a little below the edge, or double-click the same spot with the Android cursor. This works during gameplay and from the pause menu.

To disable the gesture, set `bAllowConsole=0` under `[Interface]` in your Player data's `Fallout.ini`.

## Player data

Your Player data folder (e.g. `Documents/nv-rs/`) holds:

- **`Saves/`**: `.fos` saves and matching `.nvse` companion files
- **`Fallout.ini`**: main game configuration
- **`FalloutPrefs.ini`**: display and user preferences
- **`mods/`**: your mod folders
- **`nv-rs mod files/`**: files mods write during play, such as settings. Not a mod installation folder.

nv-rs creates any missing folders here when you choose the location, and again whenever you open the app.

## Tale of Two Wastelands (TTW)

> [!WARNING]
> Tale of Two Wastelands support is experimental.

The Mod Manager doesn't run the TTW installer. Copy the installed TTW mod folder into `mods/`, and put TTW's `FalloutCustom.ini` into `nv-rs mod files/` in your Player data folder.

A minimal `FalloutCustom.ini`:

```ini
[General]
; Use TTW's starting quest for New Game
SCharGenQuest=001FFFF8
; Skip the default New Vegas intro
SIntroMovie=

[BackgroundLoad]
; Enable background loading of lip-sync files, as TTW expects
bBackgroundLoadLipFiles=1
```

## Reporting a problem

The **Troubleshooting** panel on Home shows the latest launch log as it's written. **Copy logs** puts the whole log on the clipboard. **Report issue** does the same, then opens a GitHub issue with the device, build, commit, GPU driver, and last startup stage filled in. Add what you saw and paste the log where it says `[ PASTE LOG HERE ]`.

For stutter, note whether it happens the first time through a scene or again on a second visit.

If you have `adb`, start this before tapping Play and include the relevant lines:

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
# Install on a connected test device:
adb install -r android/app/build/outputs/apk/debug/nv-rs-android-debug.apk
```

For checks without an NDK or phone, install the Rust target as above and run:

```sh
cargo test --locked -p nv-android -p nv-android-settings
cargo check --locked --target aarch64-linux-android --workspace
```

The [Android check workflow](../.github/workflows/android.yml) also runs the Java host tests for mod ordering, legacy cleanup, Player data paths, profile locking, driver archives, and the snapshot codec, walk and index.
