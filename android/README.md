# Playing nv-rs on Android

**[Download the Android preview APK](https://github.com/LuMarans30/nv-rs/releases).** Choose `nv-rs-android-arm64-v8a.apk` from an Android preview release. You need a 64-bit ARM device running Android 8.0 (API 26) or newer, your own extracted PC installation of **Fallout: New Vegas**, and a **controller** for gameplay.

To update, download and install the newer preview APK without uninstalling nv-rs.

## First launch

| Folder | Example | How nv-rs uses it |
| --- | --- | --- |
| Game installation | `Download/Fallout New Vegas/` | Read in place. Nothing is copied into app storage. |
| Player data | `Documents/nv-rs/` | Stores saves and settings directly, plus the source folders for mods. This folder survives uninstall. |

1. Install the APK and open **nv-rs -> Settings -> Game files -> Choose folder**. In the system picker, choose the installation folder containing `FalloutNV.exe`, `Fallout_default.ini`, and `Data/`. Confirm "Use this folder".
2. In **Settings -> Player data -> Choose folder**, create or select a dedicated local folder such as `Documents/nv-rs` and grant access.
3. Tap **Home -> Play**. The game reads the installation and your enabled mods directly from the selected folders, so the first launch needs no copying and no extra internal storage. Both selected folders must stay available to nv-rs: if access is lost (for example the folder is moved or its grant is revoked), Play asks you to choose it again in Settings.

### Updating game files

Use **Settings -> Game files -> Open in Files** to find the installation. Most changes are read the next time you tap **Play**; there is no copy to refresh. New Vegas uses `.esm` and `.esp` modification times to determine plugin load order, and those times are read in place.

The index a repeated Play reuses covers the installation's top level (the exe, the INIs, `Data/` itself) and the top level of `Data/`, where the plugins are. A file added, removed or replaced there is read again on the next Play; a change deeper inside an existing folder (for example `Data/textures/fx/new.dds`) is read the next time one of those levels changes, as for an enabled mod's folder. **Settings -> Maintenance -> Re-scan game files** makes the next Play read the installation again, whatever changed.

Upgrading from an older release removes the copies it kept in app storage (`game/`, `folder mods/`, and `modgame/`) automatically when Home opens, or before Play, which reclaims that space immediately.

The game needs seekable local storage: `FalloutNV.exe`, the `.bsa` archives, and the plugins are opened with positional reads. A folder from a cloud or virtual document provider is refused with a message before the game starts.

## Local mods

Use **Mod Manager -> Open in Files** to go straight to `mods/` and put one folder per mod there. This folder is created when you choose your Player data folder. For example, `mods/My Mod/MyMod.esp` and `mods/My Mod/Data/MyMod.esp` are both supported. If there's a `Data/` folder inside a mod, only its contents are used. You can also tap **Add mod** in **Mod Manager** to unpack a local ZIP or 7z into `mods/`. Archives that need an installer with choices or scripts aren't supported.

**Play** reads the enabled mods directly from this folder, layered over the base game in the order below. Nothing is copied into app-private storage. Finish copying files in Files first; abandoned staging files are cleaned up.

The first Play after a change indexes the mods folder and the installation (a few seconds for a large modpack, with the phase shown on Home); later Plays reuse that index while the game folder, the mods folder, and every enabled mod's folder and its `Data/` are unchanged. Anything the Mod Manager changes always re-indexes, as do files added, removed or replaced at those levels. A file added deep inside an existing mod subfolder (for example `Data/textures/fx/new.dds`) is indexed the next time one of those folders changes; **Settings -> Maintenance -> Re-scan mods** reads the mods again, whatever changed.

Drag a mod's handle (or tap its name for move actions) to set file priority. Lower enabled mods override matching files above them. This order is saved in `mods/.nv-rs-order`; new folders appear at the end in alphabetical order.

Plugin load order uses file modification times, not the order in Mod Manager. **Add mod** doesn't preserve archive timestamps. If a mod needs specific plugin timestamps, extract it with a tool that preserves them and put the extracted folder in `mods/`.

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

Use **Settings -> Player data -> Open in Files** to find your profile. Choosing a Player data folder creates `Saves/`, `mods/`, and `nv-rs mod files/` if they don't already exist. The launcher also creates any missing folders in the saved location when you open the app.

- **`Documents/nv-rs/`** (or the player data folder you chose)
  - **`Saves/`:** `.fos` saves and matching `.nvse` companion files
  - **`Fallout.ini`:** main game configuration
  - **`FalloutPrefs.ini`:** display and user preferences
  - **`mods/`:** contains mod folders
  - **`nv-rs mod files/`:** files written by mods during play, such as settings. Not a mod installation folder.

## Tale of Two Wastelands (TTW)

> [!WARNING]
> Tale of Two Wastelands support is experimental.

The Mod Manager doesn't run the TTW installer. Copy the installed TTW mod folder into the `mods/` folder.

In your Player data folder, put TTW's `FalloutCustom.ini` inside `nv-rs mod files/`. Here's a minimal `FalloutCustom.ini`:

```ini
[General]
; Use TTW’s starting quest for New Game
SCharGenQuest=001FFFF8
; Skip the default New Vegas intro
SIntroMovie=

[BackgroundLoad]
; Enable background loading of lip-sync files, as TTW expects
bBackgroundLoadLipFiles=1
```

## Reporting a problem

On Home, the **Troubleshooting** panel shows the latest launch log as it is written; tap into it to select text. **Copy logs** puts the whole log on the clipboard, and **Report issue** opens a new GitHub issue with the device, build, commit, GPU driver, and last startup stage filled in; add what you saw and paste the log there. The log stays in app-private storage and is never uploaded automatically.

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
# Install on a connected test device:
adb install -r android/app/build/outputs/apk/debug/nv-rs-android-debug.apk
```

For checks without an NDK or phone, install the Rust target as above and run:

```sh
cargo test --locked -p nv-android -p nv-android-settings
cargo check --locked --target aarch64-linux-android --workspace
```

The [Android check workflow](../.github/workflows/android.yml) also runs the Java host tests for mod ordering and legacy cleanup, Player data paths, profile locking, driver archives, and the snapshot codec, walk and index.
