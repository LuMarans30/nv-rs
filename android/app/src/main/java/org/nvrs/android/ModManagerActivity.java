package org.nvrs.android;

import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

public final class ModManagerActivity extends Page {
    private static final int PICK_ARCHIVE = 1;
    private static final int BROWSE_MODS = 2;
    private static final int INSTALL_FOMOD = 3;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    // Main-thread only. The operation has no Activity owner; only a resumed page receives UI updates.
    private static ModManagerActivity active;
    private static LauncherWork.Operation<ModStore.Change> observed;
    private static ModStore.Change pendingInstaller;
    private android.app.AlertDialog overwriteDialog;
    private static Outcome outcome;

    private static final class Outcome {
        final String text;
        final boolean error;
        Outcome(String text, boolean error) { this.text = text; this.error = error; }
    }

    private final class Mod {
        final String key;
        final LinearLayout row;
        final TextView priority, title;
        final Switch toggle;
        final ImageButton handle, remove;
        final DllWarnings.Report warnings;
        boolean enabled;

        Mod(String key, boolean enabled, LinearLayout row,
                TextView priority, TextView title, Switch toggle, ImageButton handle, ImageButton remove) {
            this.key = key;
            this.warnings = displayed.warnings.get(key);
            this.enabled = enabled;
            this.row = row;
            this.priority = priority;
            this.title = title;
            this.toggle = toggle;
            this.handle = handle;
            this.remove = remove;
        }

        void updateAppearance() {
            row.setBackground(modRowBackground(ModManagerActivity.this, enabled, false));
            boolean flagged = enabled && warnings != null;
            title.setText(flagged ? "⚠ " + key : key);
            title.setContentDescription(flagged ? key + ", unsupported Windows DLLs. Tap for actions." : key);
            title.setTextColor(flagged ? ERROR_INK : enabled ? AMBER_BRIGHT : AMBER_DISABLED);
            int ink = enabled ? AMBER_DIM : AMBER_DISABLED;
            priority.setTextColor(enabled ? AMBER : AMBER_DISABLED);
            handle.setColorFilter(ink);
            remove.setColorFilter(ink);
        }
    }

    private final List<Mod> folderMods = new ArrayList<>();
    private LinearLayout folderRows, filePriorityHeader;
    private Button add, openMods, choosePlayerData;
    private TextView status, modFolderLocation;
    private String lastModFolderPath;
    private boolean ready;
    private Object openingMods;
    private Uri selectedTree;
    private ModStore.Listing displayed;
    private LauncherWork.Operation<?> watchedWork;
    private int refreshId;
    private Object viewToken = new Object();

    /** How long the handle must be held before the row starts following the finger. */
    private static final long DRAG_HOLD_MS = 150;
    private static final long DRAG_SLIDE_MS = 160L;
    private static final long DROP_SETTLE_MS = 140L;
    private static final android.animation.TimeInterpolator DRAG_EASE =
            new android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f);

    private Mod dragged;
    private float[] targetShifts;
    private Runnable pendingSettle;
    /** Touched, lit up, not yet a drag: a hold of {@link #DRAG_HOLD_MS} makes it one. */
    private boolean armed;
    private boolean dragging;
    private float dragStartY, dragY, grabOffset;
    private int dragFrom, dragTo;
    private final Runnable holdElapsed = this::beginDrag;
    private final int[] rowsLocation = new int[2], scrollLocation = new int[2];
    private final Runnable autoScroll = this::scrollDrag;
    private final Runnable workListener = this::onWorkChanged;

    @Override Tab activeTab() { return Tab.MODS; }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        page("Mod Manager");
        section("Installed mods");
        label("Import a mod archive (ZIP, 7z or FOMOD), or place one folder per mod in Files.");
        modFolderLocation = label("");
        styleReadout(this, modFolderLocation);
        LinearLayout.LayoutParams pathParams = (LinearLayout.LayoutParams) modFolderLocation.getLayoutParams();
        pathParams.topMargin = dp(8);
        pathParams.bottomMargin = dp(2);
        modFolderLocation.setLayoutParams(pathParams);
        modFolderLocation.setText(labelValue("Mods folder: ", "Not set"));

        LinearLayout tools = buttonRow();
        add = rowButton(tools, "Add mod", () -> {
            if (canEdit()) startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                    .putExtra(Intent.EXTRA_LOCAL_ONLY, true), PICK_ARCHIVE);
        });
        add.setContentDescription("Add mod (ZIP, 7z or FOMOD)");
        openMods = rowButton(tools, "Open in Files", this::openModsFolder);
        openMods.setContentDescription("Open mods folder in Files");
        choosePlayerData = button("Choose Player data folder", () -> {
            if (LauncherWork.active() == null) startActivity(new Intent(this, SettingsActivity.class)
                    .putExtra(SettingsActivity.CHOOSE_PLAYER_DATA, true));
        });
        choosePlayerData.setVisibility(View.GONE);
        status = statusLabel();
        status.setPadding(0, dp(8), 0, 0);
        endSection();

        builtInFeaturesSection();

        filePriorityHeader = subHeader("File priority", "Lower overrides");
        filePriorityHeader.setVisibility(View.GONE);
        body.addView(filePriorityHeader);
        folderRows = column(body);
        folderRows.setClipChildren(false);
        folderRows.setClipToPadding(false);
        updateControls();
    }

    private void builtInFeaturesSection() {
        // Documentation, not settings: folded so "File priority" stays the first thing in reach.
        section("Built-in engine features", open -> { });
        label("Included in the default fixes preset. Other Windows DLL plugins don't load.");
        feature("xNVSE", "FULL",
                "The New Vegas Script Extender runs without a separate loader or DLL.");
        feature("JIP LN NVSE", "FULL",
                "Includes game patches and Lutana commands.");
        feature("UI Organizer (UIO)", "FULL",
                "Adds supported UI mods to menus and the HUD.");
        feature("High-FPS timing fixes", "FULL",
                "No New Vegas Tick Fix (NVTF) needed.");
        feature("4 GB address space", "FULL",
                "No 4GB Patcher needed. Leave FalloutNV.exe unchanged.");
        feature("Strip water fix", "FULL",
                "Skips rendering hidden water beneath the Strip (No LOD Water).");
        feature("JohnnyGuitar NVSE", "PARTIAL",
                "Only editor IDs and JIP LN co-save corrections are included, not the full plugin.");
        endSection();
    }

    private void feature(String name, String badge, String detail) {
        hairline(this, body, 8, 8);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        body.addView(row, new LinearLayout.LayoutParams(-1, -2));

        TextView title = new TextView(this);
        title.setText(name);
        title.setTextColor(AMBER_BRIGHT);
        title.setTypeface(condensedTypeface(true));
        title.setTextSize(13.5f);
        row.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView tag = new TextView(this);
        tag.setText(badge);
        tag.setTextColor(badge.equals("FULL") ? AMBER_BRIGHT : AMBER);
        tag.setTypeface(monoTypeface(false));
        tag.setTextSize(10.5f);
        tag.setLetterSpacing(0.06f);
        tag.setGravity(Gravity.END);
        row.addView(tag, new LinearLayout.LayoutParams(-2, -2));

        TextView desc = label(detail);
        desc.setTextColor(AMBER_BODY);
        desc.setTextSize(12.5f);
        desc.setPadding(0, dp(2), 0, 0);
    }

    @Override protected void onResume() {
        super.onResume();
        active = this;
        LauncherWork.addListener(workListener);
        LauncherWork.Operation<?> work = LauncherWork.active();
        if (work != null) watchWork(work);
        else if (observed != null) { ready = false; updateControls(); }
        else refresh();
    }

    @Override protected void onPause() {
        flushSettle();
        if (active == this) active = null;
        if (overwriteDialog != null) {
            overwriteDialog.dismiss();
            overwriteDialog = null;
        }
        LauncherWork.removeListener(workListener);
        watchedWork = null;
        openingMods = null;
        refreshId++;
        viewToken = new Object();
        finishDrag(false);
        super.onPause();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == PICK_ARCHIVE && result == RESULT_OK) {
            change("install", "", data == null ? null : data.getData(), false);
        } else if (request == INSTALL_FOMOD) {
            if (result == RESULT_OK && data != null) {
                change("finish", data.getStringExtra(FomodInstallActivity.TOKEN), null, false);
            } else {
                outcome = new Outcome("Installation canceled. No mod added.", false);
            }
        }
    }

    private LinearLayout column(LinearLayout parent) {
        LinearLayout child = new LinearLayout(this);
        child.setOrientation(LinearLayout.VERTICAL);
        parent.addView(child);
        return child;
    }

    private LinearLayout subHeader(String leftTitle, String rightHint) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(2), dp(14), dp(2), dp(8));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        wrap.addView(row, new LinearLayout.LayoutParams(-1, -2));

        TextView left = new TextView(this);
        left.setText("[ " + leftTitle.toUpperCase(Locale.ROOT) + " ]");
        left.setTextSize(12.5f);
        left.setTextColor(AMBER);
        left.setTypeface(condensedTypeface(true));
        left.setLetterSpacing(0.09f);
        phosphorGlow(left, false);
        row.addView(left, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView right = new TextView(this);
        right.setText(rightHint.toUpperCase(Locale.ROOT));
        right.setTextSize(11f);
        right.setTextColor(AMBER_DIM);
        right.setTypeface(monoTypeface(false));
        right.setLetterSpacing(0.05f);
        row.addView(right, new LinearLayout.LayoutParams(-2, -2));

        hairline(this, wrap, 5, 0);
        return wrap;
    }

    private ImageButton borderlessIcon(int resource, String description) {
        ImageButton button = new ImageButton(this);
        button.setImageResource(resource);
        button.setScaleType(ImageView.ScaleType.CENTER);
        button.setPadding(0, 0, 0, 0);
        StateListDrawable background = new StateListDrawable();
        background.addState(new int[]{android.R.attr.state_pressed}, new ColorDrawable(0x30ffb642));
        background.addState(new int[]{android.R.attr.state_focused}, new ColorDrawable(0x20ffb642));
        background.addState(new int[0], new ColorDrawable(Color.TRANSPARENT));
        button.setBackground(background);
        button.setContentDescription(description);
        button.setTooltipText(description);
        return button;
    }

    private void showMessage(String text, boolean error) {
        status.setTextColor(error ? ERROR_INK : AMBER_DIM);
        showStatus(status, text);
    }

    private void updateControls() {
        boolean busy = observed != null || LauncherWork.active() != null;
        boolean editable = ready && !busy;
        add.setEnabled(editable && selectedTree != null);
        openMods.setEnabled(!busy && openingMods == null && selectedTree != null);
        choosePlayerData.setEnabled(!busy);
        for (Mod mod : folderMods) {
            mod.title.setEnabled(editable);
            mod.toggle.setEnabled(editable);
            mod.handle.setEnabled(editable);
            mod.remove.setEnabled(editable);
        }
    }

    private boolean canEdit() {
        return active == this && ready && observed == null && LauncherWork.active() == null
                && dragged == null && pendingSettle == null;
    }

    private void flushSettle() {
        if (pendingSettle != null) pendingSettle.run();
    }

    private void openModsFolder() {
        Uri tree = selectedTree;
        if (active != this || !openMods.isEnabled() || tree == null) return;
        // Browsing is useful even if the listing failed (e.g. a bad mod order file).
        LauncherWork.Operation<Uri> op = ModStore.modsFolder(this, tree);
        if (op == null) {
            onWorkChanged();
            return;
        }
        Object request = openingMods = new Object();
        watchWork(op);
        op.future.whenComplete((folder, failure) -> {
            if (failure != null) outcome = new Outcome(LauncherWork.message(failure), true);
            if (active != this || isFinishing() || isDestroyed() || openingMods != request) return;
            openingMods = null;
            updateControls();
            if (failure == null && tree.equals(selectedTree)
                    && !FolderPicker.openInFiles(this, folder, BROWSE_MODS)) {
                outcome = new Outcome("No file manager available. Open the folder manually.", true);
            }
        });
    }

    private static String successMessage(String action) {
        switch (action) {
            case "finish":
            case "install": return "Mod added. Tap Play to apply.";
            case "overwrite": return "Mod replaced. Tap Play to apply.";
            case "delete": return "Mod deleted.";
            case "reorder": return "Mod order saved. Applies on next launch.";
            default: return "Changes apply on next launch.";
        }
    }

    static boolean installNexus(NexusActivity context, NexusDownload download) {
        LauncherWork.Operation<ModStore.Change> op = ModStore.start(context, "install", "", download);
        if (op == null) return false;
        outcome = null;
        observe(op, "install", null, pendingInstaller);
        return true;
    }

    private void change(String action, String key, Uri archive, boolean optimistic) {
        LauncherWork.Operation<ModStore.Change> op = ModStore.start(this, action, key, ModStore.localArchive(archive));
        if (op == null) {
            // Picker results can arrive after another screen acquired the launcher slot.
            if ("install".equals(action) || "finish".equals(action) || "overwrite".equals(action)) outcome = new Outcome(
                    "Another operation is in progress. Choose the archive again when it finishes.", true);
        } else {
            outcome = null;
            observe(op, action, optimistic ? viewToken : null, null);
        }
        onWorkChanged();
    }

    private void onWorkChanged() {
        if (active != this || isFinishing() || isDestroyed()) return;
        LauncherWork.Operation<?> work = LauncherWork.active();
        if (work != null) watchWork(work);
        else if (watchedWork != null && observed == null) refresh();
        else updateControls();
    }

    private void watchWork(LauncherWork.Operation<?> work) {
        if (pendingSettle != null) {
            flushSettle();
            LauncherWork.Operation<?> current = LauncherWork.active();
            if (current == null) return;
            work = current;
        }
        if (watchedWork != work) {
            watchedWork = work;
            refreshId++; // Ignore a list result from before the operation.
            ready = false;
            finishDrag(false);
            readPlayerDataLocation();
            if (displayed == null || !Objects.equals(displayed.tree, selectedTree)) {
                renderMods(ModStore.cachedList(selectedTree));
            }
            updateControls();
        }
        showOperationPhase();
    }

    private void showOperationPhase() {
        LauncherWork.Operation<?> work = LauncherWork.active();
        if (active != this || work == null) return;
        showMessage(work.status, false);
    }

    private static void observe(LauncherWork.Operation<ModStore.Change> op, String action, Object origin,
            ModStore.Change resumeOnFailure) {
        observed = op;
        if ("install".equals(action) || "finish".equals(action) || "overwrite".equals(action)) pendingInstaller = null;
        op.future.whenComplete((change, failure) -> {
            if (observed != op) return;
            observed = null;
            String success = successMessage(action);
            if (failure != null) {
                if (resumeOnFailure != null) pendingInstaller = resumeOnFailure;
                outcome = new Outcome(LauncherWork.message(failure), true);
            } else if (change != null && change.installer != null) pendingInstaller = change;
            else if (outcome == null) outcome = new Outcome(success, false);
            ModManagerActivity page = active;
            if (page == null || page.isFinishing() || page.isDestroyed()) return;
            LauncherWork.Operation<?> next = LauncherWork.active();
            if (next != null) {
                page.watchWork(next);
            } else if (failure == null && origin == page.viewToken && !outcome.error) {
                // Keep the optimistic rows and their current focus/scroll position.
                page.watchedWork = null;
                page.ready = true;
                page.updateControls();
                page.showMessage(success, false);
                outcome = null;
            } else {
                page.refresh();
            }
        });
    }

    private void readPlayerDataLocation() {
        PlayerData.Location location = PlayerData.location(this);
        selectedTree = location.tree;
        String path = selectedTree == null ? "Not set" : location.label
                + (location.label.endsWith("/") ? "" : "/") + PlayerDataTree.MODS_FOLDER + "/";
        if (!path.equals(lastModFolderPath)) {
            lastModFolderPath = path;
            modFolderLocation.setText(labelValue("Mods folder: ", path));
        }
        choosePlayerData.setVisibility(selectedTree == null ? View.VISIBLE : View.GONE);
    }

    private void confirmOverwrite(ModStore.Change pending) {
        if (overwriteDialog != null) return;
        overwriteDialog = showDialog(this, dialogBuilder(this, "Overwrite installed mod?")
                .setMessage("“" + pending.conflict + "” is already installed.")
                .setPositiveButton("Overwrite", (dialog, which) -> resolveConflict(pending, true))
                .setNegativeButton("Cancel", (dialog, which) -> resolveConflict(pending, false))
                .setOnCancelListener(dialog -> resolveConflict(pending, false)));
    }

    private void resolveConflict(ModStore.Change pending, boolean overwrite) {
        if (active != this || pendingInstaller != pending) return;
        overwriteDialog = null;
        pendingInstaller = null;
        if (overwrite) {
            change("overwrite", pending.installer, null, false);
            return;
        }
        java.io.File files = getFilesDir();
        LauncherWork.reader().execute(() -> {
            try { ModStage.open(files.toPath(), pending.installer).discard(); }
            catch (java.io.IOException e) { android.util.Log.d("nv-rs", "Installer cleanup: " + e.getMessage()); }
        });
        outcome = new Outcome("Installation canceled. Installed mod unchanged.", false);
        refresh();
    }

    private void refresh() {
        flushSettle();
        watchedWork = null;
        ready = false;
        viewToken = new Object();
        int id = ++refreshId;
        if (pendingInstaller != null) {
            updateControls();
            if (pendingInstaller.conflict != null) {
                confirmOverwrite(pendingInstaller);
                return;
            }
            String token = pendingInstaller.installer;
            pendingInstaller = null;
            startActivityForResult(new Intent(this, FomodInstallActivity.class)
                    .putExtra(FomodInstallActivity.TOKEN, token), INSTALL_FOMOD);
            return;
        }
        readPlayerDataLocation();
        if (displayed != null && !Objects.equals(displayed.tree, selectedTree)) renderMods(null);
        updateControls();
        if (outcome != null) showMessage(outcome.text, outcome.error);
        else showMessage("Reading installed mods…", false);
        ModStore.list(this).whenComplete((list, error) -> MAIN.post(() -> {
            if (active != this || isDestroyed() || isFinishing() || id != refreshId) return;
            LauncherWork.Operation<?> work = LauncherWork.active();
            if (work != null) {
                watchWork(work);
                return;
            }
            if (observed != null) return;
            readPlayerDataLocation();
            if (list != null && !Objects.equals(list.tree, selectedTree)) {
                refresh();
                return;
            }
            renderMods(list);
            ready = true;
            updateControls();
            if (error != null) showMessage(LauncherWork.message(error), true);
            else if (outcome != null) showMessage(outcome.text, outcome.error);
            else if (selectedTree == null) showMessage("Choose a Player data folder to add mods.", false);
            else showMessage(folderMods.isEmpty() ? "No mods yet." : "", false);
            outcome = null;
        }));
    }

    private void renderMods(ModStore.Listing list) {
        displayed = list;
        folderMods.clear();
        folderRows.removeAllViews();
        if (list != null) {
            String[] lines = list.rows.split("\n");
            String widestBadge = "#" + Math.max(9, lines.length);
            for (String line : lines) {
                String[] fields = line.split("\t", 2);
                if (fields.length == 2) addMod(fields[1], fields[0].equals("1"), widestBadge);
            }
        }
        filePriorityHeader.setVisibility(folderMods.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void addMod(String key, boolean enabled, String widestBadge) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(6), dp(5), dp(4), dp(5));

        ImageButton handle = borderlessIcon(R.drawable.ic_drag_handle, "Reorder " + key);
        row.addView(handle, new LinearLayout.LayoutParams(dp(36), dp(48)));

        TextView priority = new TextView(this);
        priority.setText("#" + (folderMods.size() + 1));
        priority.setTypeface(monoTypeface(true));
        priority.setTextSize(11.5f);
        priority.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        priority.setSingleLine(true);
        int badgeWidth = (int) Math.ceil(priority.getPaint().measureText(widestBadge)) + dp(6);
        row.addView(priority, new LinearLayout.LayoutParams(badgeWidth, -2));

        TextView title = new TextView(this);
        title.setTextSize(14.5f);
        title.setTypeface(condensedTypeface(false));
        title.setLineSpacing(0f, 1.12f);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setFocusable(true);
        title.setMinHeight(dp(48));
        title.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0, -2, 1);
        titleParams.setMarginEnd(dp(6));
        row.addView(title, titleParams);

        Switch toggle = new Switch(this);
        styleSwitch(this, toggle);
        toggle.setContentDescription("Enable " + key);
        toggle.setMinHeight(dp(48));
        toggle.setChecked(enabled);
        row.addView(toggle);

        ImageButton remove = borderlessIcon(R.drawable.ic_delete_mod, "Delete " + key);
        LinearLayout.LayoutParams removeParams = new LinearLayout.LayoutParams(dp(38), dp(48));
        removeParams.setMarginStart(dp(2));
        row.addView(remove, removeParams);

        Mod mod = new Mod(key, enabled, row, priority, title, toggle, handle, remove);
        remove.setOnClickListener(v -> confirmDelete(mod));
        title.setOnClickListener(v -> showActions(mod));
        handle.setOnClickListener(v -> showActions(mod));
        handle.setOnTouchListener((v, event) -> onHandleTouch(mod, v, event));
        toggle.setOnCheckedChangeListener((v, on) -> {
            if (mod.enabled == on) return;
            if (!canEdit() || row.getParent() == null) {
                toggle.setChecked(mod.enabled);
                return;
            }
            mod.enabled = on;
            mod.updateAppearance();
            change(on ? "enable" : "disable", key, null, true);
        });
        mod.updateAppearance();
        folderMods.add(mod);
        LinearLayout.LayoutParams card = new LinearLayout.LayoutParams(-1, -2);
        card.bottomMargin = dp(7);
        folderRows.addView(row, card);
    }

    private void showActions(Mod mod) {
        if (!canEdit() || mod.row.getParent() == null) return;
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        if (mod.enabled && mod.warnings != null) {
            labels.add("View warnings");
            actions.add(() -> showDialog(this, dialogBuilder(this, mod.key)
                    .setMessage(mod.warnings.details()).setPositiveButton("Close", null)));
        }
        int index = folderMods.indexOf(mod);
        if (index > 0) {
            labels.add("Move up"); actions.add(() -> moveMod(mod, folderMods.indexOf(mod) - 1));
            labels.add("Move to top"); actions.add(() -> moveMod(mod, 0));
        }
        if (index >= 0 && index < folderMods.size() - 1) {
            labels.add("Move down"); actions.add(() -> moveMod(mod, folderMods.indexOf(mod) + 1));
            labels.add("Move to bottom"); actions.add(() -> moveMod(mod, folderMods.size() - 1));
        }
        labels.add(mod.enabled ? "Disable" : "Enable");
        actions.add(() -> mod.toggle.setChecked(!mod.enabled));
        labels.add("Delete");
        actions.add(() -> confirmDelete(mod));
        showChoices(this, mod.key, labels.toArray(new String[0]), (d, which) -> {
            if (canEdit() && mod.row.getParent() != null) actions.get(which).run();
        });
    }

    private void confirmDelete(Mod mod) {
        if (!canEdit() || mod.row.getParent() == null) return;
        showDialog(this, dialogBuilder(this, "Delete mod?")
                .setMessage("Delete \"" + mod.key + "\" from Player data/mods/?")
                .setNegativeButton("Cancel", null).setPositiveButton("Delete", (d, w) -> {
                    if (canEdit() && mod.row.getParent() != null) {
                        change("delete", mod.key, null, false);
                    }
                }));
    }

    private void moveMod(Mod mod, int to) {
        if (!canEdit()) return;
        int from = folderMods.indexOf(mod);
        if (from < 0 || from == to || to < 0 || to >= folderMods.size()) return;
        folderMods.remove(from);
        folderMods.add(to, mod);
        folderRows.removeViewAt(from);
        folderRows.addView(mod.row, to);
        List<String> names = new ArrayList<>(folderMods.size());
        for (int i = 0; i < folderMods.size(); i++) {
            Mod item = folderMods.get(i);
            item.priority.setText("#" + (i + 1));
            names.add(item.key);
        }
        change("reorder", String.join("\n", names), null, true);
    }

    private boolean onHandleTouch(Mod mod, View handle, MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (!canEdit() || folderMods.size() < 2) return false;
                dragged = mod;
                dragFrom = dragTo = folderMods.indexOf(mod);
                dragStartY = dragY = event.getRawY();
                folderRows.getLocationOnScreen(rowsLocation);
                grabOffset = dragY - rowsLocation[1] - mod.row.getTop();
                scroll.requestDisallowInterceptTouchEvent(true);
                // The row lights up first and only follows the finger once the touch is held:
                // a scroll that starts on the handle must not reorder anything.
                armed = true;
                mod.row.setBackground(modRowBackground(this, mod.enabled, true));
                mod.handle.setPressed(true);
                MAIN.postDelayed(holdElapsed, DRAG_HOLD_MS);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (dragged != mod) return false;
                dragY = event.getRawY();
                if (armed) {
                    // Moved before the hold was up: that was a scroll or a swipe, not a drag.
                    if (Math.abs(dragY - dragStartY) > ViewConfiguration.get(this).getScaledTouchSlop()) {
                        finishDrag(false);
                    }
                    return true;
                }
                if (dragging) {
                    previewDrag();
                    scroll.removeCallbacks(autoScroll);
                    if (edgeScroll() != 0) scroll.postOnAnimation(autoScroll);
                }
                return true;
            case MotionEvent.ACTION_UP:
                if (dragged != mod) return false;
                boolean tap = !dragging;
                finishDrag(true);
                if (tap) handle.performClick();
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_CANCEL:
                if (dragged != mod) return false;
                finishDrag(false);
                return true;
            default:
                return dragged == mod;
        }
    }

    /** The touch was held: the lit row becomes the drag. */
    private void beginDrag() {
        if (!armed || dragged == null) return;
        armed = false;
        dragging = true;
        targetShifts = new float[folderMods.size()];
        // Ignore the global touch-feedback switch: some phones filter view haptics through it.
        int haptic = android.os.Build.VERSION.SDK_INT >= 30
                ? android.view.HapticFeedbackConstants.CONFIRM
                : android.view.HapticFeedbackConstants.LONG_PRESS;
        dragged.handle.performHapticFeedback(haptic,
                android.view.HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
        dragged.row.setBackground(modRowBackground(this, dragged.enabled, true));
        dragged.row.animate()
                .translationZ(dp(6))
                .scaleX(1.012f)
                .scaleY(1.012f)
                .setDuration(120L)
                .setInterpolator(DRAG_EASE)
                .start();
        previewDrag();
    }

    private void previewDrag() {
        // Translate only until drop. Detaching the touched row would cancel its touch stream.
        folderRows.getLocationOnScreen(rowsLocation);
        View row = dragged.row;
        int height = row.getHeight();
        LinearLayout.LayoutParams margins = (LinearLayout.LayoutParams) row.getLayoutParams();
        int step = height + margins.topMargin + margins.bottomMargin;
        int count = folderMods.size();
        float requestedTop = dragY - rowsLocation[1] - grabOffset;
        int minTop = folderRows.getChildAt(0).getTop();
        int maxTop = folderRows.getChildAt(count - 1).getBottom() - height;
        float clampedTop = Math.max(minTop, Math.min(maxTop, requestedTop));
        row.setTranslationY(clampedTop - row.getTop());

        float clampedBottom = clampedTop + height;
        int to = dragTo;
        while (to > 0) {
            int prevIndex = to - 1 < dragFrom ? to - 1 : to;
            View prev = folderRows.getChildAt(prevIndex);
            float visualTop = prev.getTop() + (to - 1 < dragFrom ? 0f : -step);
            if (clampedTop < visualTop + prev.getHeight() * 0.35f) to--;
            else break;
        }
        if (to == dragTo) {
            while (to < count - 1) {
                int nextIndex = to + 1 > dragFrom ? to + 1 : to;
                View next = folderRows.getChildAt(nextIndex);
                float visualTop = next.getTop() + (to + 1 > dragFrom ? 0f : step);
                if (clampedBottom > visualTop + next.getHeight() * 0.65f) to++;
                else break;
            }
        }
        if (to == dragTo) return;
        dragTo = to;

        for (int i = 0; i < count; i++) {
            if (i == dragFrom) continue;
            int shift = i >= to && i < dragFrom ? 1 : i <= to && i > dragFrom ? -1 : 0;
            float target = shift * step;
            if (targetShifts != null && targetShifts[i] != target) {
                targetShifts[i] = target;
                folderRows.getChildAt(i).animate()
                        .translationY(target)
                        .setDuration(DRAG_SLIDE_MS)
                        .setInterpolator(DRAG_EASE)
                        .start();
            }
        }
    }

    private int edgeScroll() {
        scroll.getLocationOnScreen(scrollLocation);
        int edge = Math.min(dp(56), scroll.getHeight() / 3);
        if (edge <= 0) return 0;
        float topDist = (scrollLocation[1] + edge) - dragY;
        if (topDist > 0f) {
            float t = Math.min(1f, topDist / edge);
            return -Math.max(1, Math.round(dp(2) + dp(10) * t * t));
        }
        float bottomDist = dragY - (scrollLocation[1] + scroll.getHeight() - edge);
        if (bottomDist > 0f) {
            float t = Math.min(1f, bottomDist / edge);
            return Math.max(1, Math.round(dp(2) + dp(10) * t * t));
        }
        return 0;
    }

    private void scrollDrag() {
        if (!dragging) return;
        int delta = edgeScroll();
        if (delta == 0) return;
        int before = scroll.getScrollY();
        scroll.scrollBy(0, delta);
        if (before == scroll.getScrollY()) return;
        previewDrag();
        scroll.postOnAnimation(autoScroll);
    }

    private void finishDrag(boolean commit) {
        if (dragged == null) return;
        Mod mod = dragged;
        int from = dragFrom;
        int to = dragTo;
        boolean wasDragging = dragging;
        dragged = null;
        armed = false;
        dragging = false;
        targetShifts = null;
        MAIN.removeCallbacks(holdElapsed);
        mod.handle.setPressed(false);
        scroll.removeCallbacks(autoScroll);
        scroll.requestDisallowInterceptTouchEvent(false);

        if (!wasDragging || !commit) {
            for (int i = 0; i < folderRows.getChildCount(); i++) {
                View child = folderRows.getChildAt(i);
                child.animate().cancel();
                child.setTranslationY(0f);
            }
            mod.row.setTranslationZ(0f);
            mod.row.setScaleX(1f);
            mod.row.setScaleY(1f);
            mod.updateAppearance();
            return;
        }

        View row = mod.row;
        int finalTop = to == from ? row.getTop()
                : to < from ? folderRows.getChildAt(to).getTop()
                : folderRows.getChildAt(to).getBottom() - row.getHeight();
        float settleY = finalTop - row.getTop();

        pendingSettle = () -> {
            pendingSettle = null;
            for (int i = 0; i < folderRows.getChildCount(); i++) {
                View child = folderRows.getChildAt(i);
                child.animate().cancel();
                child.setTranslationY(0f);
            }
            row.setTranslationZ(0f);
            row.setScaleX(1f);
            row.setScaleY(1f);
            mod.updateAppearance();
            if (to != from) moveMod(mod, to);
        };

        row.animate()
                .translationY(settleY)
                .translationZ(0f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(DROP_SETTLE_MS)
                .setInterpolator(DRAG_EASE)
                .withEndAction(() -> {
                    if (pendingSettle != null) pendingSettle.run();
                })
                .start();
    }
}
