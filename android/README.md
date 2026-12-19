# Playing nv-rs on Android

**[Download the Android preview APK](https://github.com/LuMarans30/nv-rs/releases)**: choose `nv-rs-android-arm64-v8a.apk` from an Android preview release.

You'll need:

- A 64-bit ARM device running Android 8.0 (API 26) or newer
- Your own extracted PC installation of **Fallout: New Vegas**

To update, install the newer preview APK without uninstalling. Previews published before `2026-12-09` kept copies in app storage (`game/`, `folder mods/`, `modgame/`), and upgrading to this release deletes them when Home opens or before Play, freeing that space.

## First launch

nv-rs reads the game and your mods **in place**: nothing is copied into app storage, and no extra internal storage is needed.

1. Install the APK, then open **Settings -> Game files -> Choose folder**. Pick the installation folder containing `FalloutNV.exe`, `Fallout_default.ini`, and `Data/`, and confirm "Use this folder".
2. In **Settings -> Player data -> Choose folder**, create or select a dedicated local folder such as `Documents/nv-rs`. Saves, settings, and mods live here, and the folder survives uninstall.
3. Tap **Home -> Play**.

Both folders must stay available to nv-rs: if one is moved or its access grant is revoked, Play asks you to choose it again in Settings.

The game needs seekable local storage (`FalloutNV.exe`, the `.bsa` archives, and plugins are opened with positional reads), so folders from cloud or virtual document providers are refused with a message before the game starts.

## Graphics and display

Changes in **Settings -> Graphics & display** save automatically. Sliders save on release. The frame limit saves when you pause typing or tap **Done**. The next Play uses the updated settings in your Player data folder. You don't need to edit either INI by hand.

- **Resolution** and **anisotropic filtering** are available after the first Play creates `FalloutPrefs.ini`. If the top or bottom of a menu is cut off, try **16:9**, then choose a resolution. The picture fits the screen with black bars when needed. Touch controls still use the full screen. Choose **Native** to scale the display resolution from 50% to 100% while keeping the screen's proportions, **Custom resolution** to enter a width and height in pixels, or try **16:9 -> 1280 x 720** for better performance. The filtering slider steps through Off, 2x, 4x, 8x and 15x.
- **Ambient occlusion** shades corners and contact points. Turn it on to adjust strength from 10% to 100%. **Sun shadows** can follow the sun and moon and include characters. Both effects cost GPU time; leave them off if frame rate is low.
- **Show frame rate** toggles the FPS counter. Set **Gameplay frame limit** to `0` for uncapped play.

**Reset graphics** restores the graphics and frame-rate defaults, including native resolution. Confirming the reset saves immediately. It doesn't change your touch controls or GPU driver.

### Experimental 3D

Choose **Settings -> Graphics & display -> 3D mode (experimental)**. **Off** is the default. **Parallel view** puts the left eye on the left for parallel free-viewing or a phone viewer. **Cross view** swaps the eyes for crossed-eye viewing. **Red/cyan anaglyph** uses a red lens on the left and cyan on the right.

**Depth strength** (0-150%, default 100%) controls how far the eye views separate. **Convergence distance** (50-1000 game units, default 220) sets the distance that appears at the screen plane. For free-viewing, try 50% depth first. The side-by-side modes preserve the picture's proportions and accept menu taps in either view. Touch controls remain in their normal full-screen positions; a controller hides them.

This effect reuses the rendered image and world depth, not two cameras. Edges, the HUD, water and first-person weapons can show artifacts. Scenes without world depth stay flat. This is not a full VR mode: there is no lens correction, positional tracking or recentering. Stop if viewing becomes uncomfortable.

## Touch controls

With no physical controller connected, the on-screen controls act as an Xbox controller. Connect a controller to hide them; disconnect it to bring them back.

In **Settings -> Touch controls -> Edit touch layout**, drag a control to move it, or select it and use **- / +** to resize it. **L3** is Sneak with the default bindings. The D-pad moves as one piece. Tap empty space to deselect a control and return to the menu. Tap empty space again to hide or show the menu. Choose **Save** to keep your changes, **Cancel** to discard them, or **Reset** then **Save** to restore the preset.

Tap the **Move** stick to set the gameplay movement dead zone (0-50%). The default, 24%, preserves the game's original response. Tap **Look** to adjust horizontal and vertical swipe sensitivity independently (25-250%, default 100%). These sliders don't change menu navigation or physical controllers. **Reset stick** restores the selected stick's position, size and sliders. Tap **Save** to keep the changes.

The fullscreen preview uses the same artwork and positions as the game. Back and Start sit on either side of the console gesture area, and controls snap clear of that area when moved or resized.

Turn **Tap to click in menus** off to stop taps outside the controls from acting as mouse clicks in menus. The D-pad, sticks, buttons and console gesture still work. Changes apply on the next Play.

The **Controller opacity** slider adjusts the on-screen controls from 100% (original appearance) to 0% (invisible but still active). The layout editor stays visible even at 0%.

On devices with a gyroscope, choose **Settings -> Touch controls -> Gyro mode** (**Off** by default). Swipe for large turns, then rotate the device for fine adjustments.

- **Off** (default): gyro aiming is disabled.
- **Hold LT to aim**: hold the left trigger on the screen or on the active controller. Release it to reposition the phone without moving the camera.
- **Always on:** gyro works throughout gameplay, even with both thumbs off the screen.
- **Hold Look:** keep a finger on the Look area to use gyro. With a physical controller, hold the right half of the screen instead; this enables gyro without sending a swipe.

When gyro mode is not **Off**, each gyro axis has its own sensitivity (25-500%) and inversion switch. The sliders use a nonlinear scale with **100% at the midpoint** and 50% and 225% at the quarter marks. The defaults are **200% horizontal** and **150% vertical**. At 200%, a 15-degree turn requests a 30-degree camera turn before the game's aiming adjustments. Upgrading from the original 100%/100% preset selects the new defaults; custom gains are kept. Gyro uses light smoothing and, if the device has a gravity sensor, compensates for how steeply you hold the screen.

Connecting a controller keeps the selected gyro mode. The **phone's** gyro adds to the right stick; it does not read a controller's motion sensors. For continuous motion aiming, select **Always on**. Gyro is inactive in menus, the Pip-Boy, the console and while typing. Changes apply on the next Play.

The layout, opacity, stick tuning, gyro and menu-tap settings are saved in **`nv-rs-touch-layout.ini`** in your **Player data** folder. Copy that file to another device's Player data folder to transfer your controls. After reinstalling, select the same folder to use them again. On upgrade, opening Settings or starting Play imports your previous device settings once, unless the folder already has a touch INI.

- **Move:** touch and drag in the lower left or on the Move stick. The stick centres where your thumb lands.
- **Look:** swipe across the right half, starting outside a button. Stop moving your thumb to stop turning.
- **Menus:** tap items directly (if enabled) or use the D-pad and buttons. Both sticks have fixed positions here so you can also navigate the map. Moving the Look stick changes its menu position, not the gameplay swipe area. The two icons at the top of the preset are Back and Start.

You can move, look and hold buttons at the same time. Slide across the D-pad to change direction without lifting.

## Mods

**Home -> System status** shows your **Mod profile** count. In **Mod Manager**, expand **Built-in engine features** under **Installed mods** to see what the engine already includes. These features don't count as managed mods. With the default **fixes** preset, nv-rs includes xNVSE, JIP LN NVSE, UI Organizer (UIO), the Strip water fix and its own high-FPS timing fixes. You don't need New Vegas Tick Fix (NVTF) for frame timing or the 4GB Patcher for the game's 4 GB address space.

**JohnnyGuitar NVSE support is partial:** only editor IDs and JIP LN co-save corrections are enabled by default. Most other Windows DLL plugins don't load.

**Mod Manager -> Open in Files** takes you straight to `mods/`, which is created when you choose your Player data folder. Put one folder per mod there. Both layouts work:

- `mods/My Mod/MyMod.esp`
- `mods/My Mod/Data/MyMod.esp`. If a mod contains a `Data/` folder, only its contents are used

Tap **Add mod** to choose a local ZIP, 7z or `.fomod` archive. Plain Data archives unpack directly into `mods/`. If an install matches an existing mod folder by name (ignoring case), choose **Cancel** or **Overwrite**. Overwrite replaces the entire folder, including manual edits, but keeps its file priority and enabled state.

To install from **Nexus Mods**, choose a Player data folder first. On a Fallout: New Vegas file page in your Android browser, choose **Mod manager download**, then open the `nxm://newvegas/mods/.../files/...` link with **nv-rs**. Check the mod and file IDs and tap **Install**. If no key is saved, paste a [personal Nexus API key](https://www.nexusmods.com/users/myaccount?tab=api) from the same account and tap **Save & install**. The download goes straight into the normal installer. Nexus imports use the mod title when available, unless a FOMOD installer supplies its own name. If the link expires, request a new one on Nexus. If your browser blocks external apps, use **Manual download** and **Add mod** instead.

Use **Settings -> Nexus Mods** above **Maintenance** to set, replace, or forget the key. **Cancel** discards your edits without changing a saved key. The app encrypts the API key with AES-256-GCM using a key in Android Keystore. Only the encrypted record is saved in app-private preferences, not in Player data. Existing plaintext keys are migrated on the first successful read in Settings or a Nexus download. The app uses the Internet permission to request a download URL from Nexus and stream the archive. Local imports still work offline.

If the archive contains `fomod/ModuleConfig.xml`, the Mod Manager opens an installer. Choose options and tap **Next**. Later steps can depend on earlier choices, files in the game's `Data/` folder and enabled mods. The installer checks the base profile's `plugins.txt` to distinguish active and inactive plugins. Official masters and plugins supplied by enabled mods count as active. Tap **Back** to change a choice or **Cancel** to leave without adding the mod. On the review page, check the file count, unpacked size and any warnings, then tap **Install**. Installers without questions go straight to review.

Keep enough internal storage free for the archive and selected files while installing. Starting Play, starting a local import, or successfully importing another archive from Nexus clears an unfinished installer. A failed Nexus download leaves it intact. Installers that require running `script.cs` aren't supported.

**Unsupported DLLs:** Local and Nexus imports stop before the installer opens if the archive contains an unsupported Windows DLL, even in an optional component. A reference to a DLL supplied separately does not count. Existing mods and folders copied manually in Files are still checked on **Play**. Tap a mod marked with a warning triangle, then choose **View warnings** for the file paths. After deeper edits, use **Settings -> Maintenance -> Re-scan mods**, then **Play**.

An enabled `.esp` doesn't mean its Windows DLL is running. For example, FOV Slider relies on commands from `MCM.dll` that nv-rs doesn't provide. The default **fixes** preset keeps your previous field of view if a script tries to set it to zero after VATS. This doesn't enable MCM. To allow the original writes, set `bNVSEFOVGuard=0` under `[nv-rs Fixes]` in `Fallout.ini`.

Enabled mods are layered over the base game. Two kinds of order matter:

- **File priority** follows the Mod Manager list: lower enabled mods override matching files above them. New installs go at the bottom of the list. Drag a mod's handle (or tap its name for move actions) to reorder. The order is saved in `mods/.nv-rs-order`.
- **Plugin load order** uses the `.esm`/`.esp` files' modification times, not the Mod Manager list. **Add mod** doesn't preserve archive timestamps. If a mod needs specific plugin timestamps, extract it with a tool that preserves them and put the folder in `mods/`.

## Updating files

Settings and Mod Manager have **Open in Files** shortcuts that jump straight to the relevant folder. Most changes are read on the next Play.

To keep launches fast, Play reuses an index that watches:

- The installation's top level (the exe, the INIs, `Data/` itself)
- The top level of `Data/`, where the plugins are
- The `mods/` folder, plus each enabled mod's folder and its `Data/`

A file added, removed, or replaced at those levels, or any change made in Mod Manager, re-indexes on the next Play (can take a few seconds for a large modpack).

A change deeper inside an existing folder (for example `Data/textures/fx/new.dds`) is picked up the next time one of the watched levels changes. **Settings -> Maintenance -> Re-scan game files** and **Re-scan mods** force that folder to be read again in full, whatever changed.

## Controls and GPU drivers

- **Controller:** connect one through Android to use the game's Xbox-style controls. A DualShock 4 has been tested over Bluetooth.
- **GPU driver:** by default nv-rs uses the phone's system Vulkan driver. On a 64-bit Adreno device with KGSL running **Android 9 or newer**, you can try a trusted Turnip ADPKG ZIP: **Settings -> GPU driver -> Import ZIP**, then **Choose driver**. If a custom driver starts but never confirms its first frame, the next launch falls back to stock.

## Typing and the console

The Android keyboard opens automatically for the player-name prompt and other text-edit menus, including JIP LN NVSE text prompts. Edit the text and tap **OK** to submit; for single-line prompts the keyboard's **Done** key works too. If you hide the keyboard, tap the text field to bring it back.

To bring up the console and keyboard, double-tap near the **top center** of the screen, a little below the edge, or double-click the same spot with the Android cursor. This works during gameplay and from the pause menu.

To disable the gesture, set `bAllowConsole=0` under `[Interface]` in your Player data's `Fallout.ini`.

## Player data

Your Player data folder (e.g. `Documents/nv-rs/`) holds:

- **`Saves/`**: `.fos` saves and matching `.nvse` companion files
- **`Fallout.ini`**: main game configuration
- **`FalloutPrefs.ini`**: display and user preferences
- **`nv-rs-touch-layout.ini`**: touch controls, created when you save or import touch settings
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

The [Android check workflow](../.github/workflows/android.yml) also runs the Java host tests for mod ordering, legacy cleanup, Player data paths, touch settings, profile locking, driver archives, and the snapshot codec, walk and index.
