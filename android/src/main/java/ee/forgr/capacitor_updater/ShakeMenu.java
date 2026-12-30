/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package ee.forgr.capacitor_updater;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.DialogInterface;
import android.hardware.SensorManager;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import com.getcapacitor.Bridge;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

public class ShakeMenu implements ShakeMenuController, ShakeDetector.Listener, ThreeFingerPinchDetector.Listener {

    static final int MAX_VISIBLE_PICKER_ITEMS = 5;

    private interface PreviewMenuAction {
        boolean run();
    }

    private CapacitorUpdaterPlugin plugin;
    private BridgeActivity activity;
    private ShakeDetector shakeDetector;
    private ThreeFingerPinchDetector pinchDetector;
    private volatile boolean isShowing = false;
    private Logger logger;
    private String gesture;

    public ShakeMenu(CapacitorUpdaterPlugin plugin, BridgeActivity activity, Logger logger, String gesture) {
        this.plugin = plugin;
        this.activity = activity;
        this.logger = logger;
        this.gesture = gesture;

        if (CapacitorUpdaterPlugin.SHAKE_MENU_GESTURE_THREE_FINGER_PINCH.equals(gesture)) {
            this.pinchDetector = new ThreeFingerPinchDetector(this, logger);
            this.pinchDetector.start(activity);
        } else {
            SensorManager sensorManager = (SensorManager) activity.getSystemService(Activity.SENSOR_SERVICE);
            if (sensorManager != null) {
                this.shakeDetector = new ShakeDetector(this);
                this.shakeDetector.start(sensorManager);
            }
        }
    }

    boolean isActivityValid() {
        return activity != null && !activity.isFinishing() && !activity.isDestroyed();
    }

    boolean isShowingForTesting() {
        return isShowing;
    }

    static String formatTruncationHint(int shownCount, int totalCount) {
        if (totalCount > MAX_VISIBLE_PICKER_ITEMS) {
            return "Showing " + shownCount + " of " + totalCount + " — type to filter";
        }
        return null;
    }

    private void updateTruncationHint(TextView hintView, int shownCount, int totalCount) {
        String hint = formatTruncationHint(shownCount, totalCount);
        if (hint != null) {
            hintView.setText(hint);
            hintView.setVisibility(View.VISIBLE);
        } else {
            hintView.setVisibility(View.GONE);
        }
    }

    void safeDismiss(Dialog dialog) {
        if (dialog == null) {
            return;
        }
        try {
            if (dialog.isShowing()) {
                dialog.dismiss();
            }
        } catch (Exception e) {
            if (logger != null) {
                logger.debug("Error dismissing dialog: " + e.getMessage());
            }
        }
    }

    private void safeDismissInterface(DialogInterface dialog) {
        if (dialog instanceof Dialog d) {
            safeDismiss(d);
            return;
        }
        if (dialog == null) {
            return;
        }
        try {
            dialog.dismiss();
        } catch (Exception e) {
            if (logger != null) {
                logger.debug("Error dismissing dialog: " + e.getMessage());
            }
        }
    }

    private boolean safeShow(Dialog dialog) {
        if (dialog == null || !isActivityValid()) {
            isShowing = false;
            return false;
        }
        try {
            dialog.show();
            return true;
        } catch (Exception e) {
            if (logger != null) {
                logger.error("Error showing dialog: " + e.getMessage());
            }
            isShowing = false;
            return false;
        }
    }

    private void runOnUiThreadIfValid(Runnable action) {
        if (!isActivityValid()) {
            isShowing = false;
            return;
        }
        activity.runOnUiThread(() -> {
            if (!isActivityValid()) {
                isShowing = false;
                return;
            }
            action.run();
        });
    }

    public boolean usesGesture(String gesture) {
        return this.gesture != null && this.gesture.equals(gesture);
    }

    @Override
    public void pause() {
        if (shakeDetector != null) {
            shakeDetector.stop();
        }
    }

    @Override
    public void resume() {
        if (shakeDetector != null) {
            shakeDetector.resume();
        }
    }

    public void stop() {
        if (shakeDetector != null) {
            shakeDetector.stop();
        }
        if (pinchDetector != null) {
            pinchDetector.stop();
        }
    }

    @Override
    public void onShakeDetected() {
        onMenuGestureDetected("Shake");
    }

    @Override
    public void onThreeFingerPinchDetected() {
        onMenuGestureDetected("Three finger pinch");
    }

    private void onMenuGestureDetected(String gestureName) {
        logger.info(gestureName + " detected");

        if (!isActivityValid()) {
            logger.info("Shake menu ignored because activity is not valid");
            return;
        }

        boolean canShowPreviewMenu = Boolean.TRUE.equals(plugin.shakeMenuEnabled) && plugin.hasActivePreviewSession();
        boolean canShowChannelSelector = Boolean.TRUE.equals(plugin.shakeChannelSelectorEnabled);
        if (!canShowPreviewMenu && !canShowChannelSelector) {
            if (Boolean.TRUE.equals(plugin.shakeMenuEnabled)) {
                logger.info("Shake preview menu ignored because no preview session is active");
            } else {
                logger.info("Shake menu is disabled");
            }
            return;
        }

        // Prevent multiple dialogs
        synchronized (this) {
            if (isShowing) {
                logger.info("Dialog already showing");
                return;
            }
            isShowing = true;
        }

        if (canShowPreviewMenu) {
            showDefaultMenu();
        } else {
            showChannelSelector();
        }
    }

    private void showDefaultMenu() {
        runOnUiThreadIfValid(() -> {
            try {
                if (!plugin.hasActivePreviewSession()) {
                    logger.info("Shake preview menu ignored because no preview session is active");
                    isShowing = false;
                    return;
                }

                showPreviewActionsMenu(Boolean.TRUE.equals(plugin.shakeChannelSelectorEnabled));
            } catch (Exception e) {
                logger.error("Error showing shake menu: " + e.getMessage());
                isShowing = false;
            }
        });
    }

    private void showPreviewActionsMenu(boolean includeChannelSelector) {
        if (!isActivityValid()) {
            isShowing = false;
            return;
        }
        String appName = activity.getPackageManager().getApplicationLabel(activity.getApplicationInfo()).toString();
        String title = "Preview " + appName + " Menu";
        String message = "Reload, switch, or leave the current preview.";
        final boolean[] openingNestedSelector = { false };
        final boolean[] previewActionRunning = { false };
        final AlertDialog[] dialogRef = { null };
        List<Button> buttons = new ArrayList<>();

        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        int horizontalPadding = dpToPx(16);
        int verticalPadding = dpToPx(8);
        layout.setPadding(horizontalPadding, verticalPadding, horizontalPadding, verticalPadding);

        addPreviewMenuButton(layout, buttons, "Reload preview", () -> {
            AlertDialog dialog = dialogRef[0];
            previewActionRunning[0] = true;
            setPreviewMenuButtonsEnabled(buttons, false);
            logger.info("Reloading webview");
            runPreviewMenuAction(dialog, "Could not reload the test app.", "Error reloading test app: ", () ->
                plugin.reloadPreviewSessionFromShakeMenu()
            );
        });

        if (plugin.previewMenuPreviews().length() > 0) {
            addPreviewMenuButton(layout, buttons, "Switch preview", () -> {
                AlertDialog dialog = dialogRef[0];
                openingNestedSelector[0] = true;
                safeDismiss(dialog);
                showPreviewSelector();
            });
        }

        if (includeChannelSelector) {
            addPreviewMenuButton(layout, buttons, "Switch channel", () -> {
                AlertDialog dialog = dialogRef[0];
                openingNestedSelector[0] = true;
                safeDismiss(dialog);
                showChannelSelector();
            });
        }

        addPreviewMenuButton(layout, buttons, "Leave test app", () -> {
            AlertDialog dialog = dialogRef[0];
            previewActionRunning[0] = true;
            setPreviewMenuButtonsEnabled(buttons, false);
            runPreviewMenuAction(dialog, "Could not leave the test app.", "Error leaving test app: ", () ->
                plugin.leavePreviewSessionFromShakeMenu()
            );
        });

        addPreviewMenuButton(layout, buttons, "Close menu", () -> {
            AlertDialog dialog = dialogRef[0];
            if (dialog != null) {
                logger.info("Shake menu cancelled");
                safeDismiss(dialog);
                isShowing = false;
            }
        });

        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setTitle(title);
        builder.setMessage(message);
        builder.setView(layout);

        AlertDialog dialog = builder.create();
        dialogRef[0] = dialog;
        dialog.setOnDismissListener((dialogInterface) -> {
            if (!openingNestedSelector[0] && !previewActionRunning[0]) {
                isShowing = false;
            }
        });
        safeShow(dialog);
    }

    private void addPreviewMenuButton(LinearLayout layout, List<Button> buttons, String title, Runnable action) {
        Button button = new Button(activity);
        button.setAllCaps(false);
        button.setText(title);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        );
        params.setMargins(0, 0, 0, dpToPx(8));
        button.setLayoutParams(params);
        button.setOnClickListener((view) -> action.run());
        buttons.add(button);
        layout.addView(button);
    }

    private void runPreviewMenuAction(AlertDialog dialog, String failureMessage, String errorPrefix, PreviewMenuAction action) {
        new Thread(() -> {
            String errorMessage = null;
            try {
                if (!action.run()) {
                    errorMessage = failureMessage;
                }
            } catch (Exception e) {
                logger.error(errorPrefix + e.getMessage());
                errorMessage = errorPrefix + e.getMessage();
            }
            final String finalErrorMessage = errorMessage;
            runOnUiThreadIfValid(() -> {
                safeDismiss(dialog);
                if (finalErrorMessage != null) {
                    showError(finalErrorMessage);
                } else {
                    isShowing = false;
                }
            });
        }).start();
    }

    private void setPreviewMenuButtonsEnabled(List<Button> buttons, boolean enabled) {
        for (Button button : buttons) {
            if (!enabled && "Close menu".equals(button.getText().toString())) {
                continue;
            }
            button.setEnabled(enabled);
        }
    }

    private void showPreviewSelector() {
        runOnUiThreadIfValid(() -> {
            try {
                JSArray previewsRaw = plugin.previewMenuPreviews();
                List<JSObject> previews = new ArrayList<>();
                for (int i = 0; i < previewsRaw.length(); i++) {
                    Object raw = previewsRaw.opt(i);
                    if (raw instanceof JSObject preview) {
                        previews.add(preview);
                    } else if (raw instanceof JSONObject json) {
                        previews.add(JSObject.fromJSONObject(json));
                    }
                }

                if (previews.isEmpty()) {
                    showError("No saved previews available on this device.");
                    return;
                }

                presentPreviewPicker(previews);
            } catch (Exception e) {
                logger.error("Error showing preview selector: " + e.getMessage());
                isShowing = false;
            }
        });
    }

    private String previewLabel(JSObject preview) {
        String name = preview.optString("name", "");
        JSObject bundle = preview.getJSObject("bundle");
        String version = bundle == null ? "" : bundle.optString("version", "");
        String label = !name.isEmpty() ? name : !version.isEmpty() ? version : preview.optString("id", "Preview");
        if (preview.optBoolean("isActive", false)) {
            label += " (current)";
        }
        return label;
    }

    private void presentPreviewPicker(List<JSObject> previews) {
        if (!isActivityValid()) {
            isShowing = false;
            return;
        }
        try {
            AlertDialog.Builder builder = new AlertDialog.Builder(activity);
            builder.setTitle("Select Preview");

            LinearLayout layout = new LinearLayout(activity);
            layout.setOrientation(LinearLayout.VERTICAL);
            int padding = dpToPx(16);
            layout.setPadding(padding, padding, padding, padding);

            EditText searchField = new EditText(activity);
            searchField.setHint("Search previews...");
            searchField.setSingleLine(true);
            layout.addView(searchField);

            TextView hintView = new TextView(activity);
            hintView.setPadding(0, dpToPx(4), 0, dpToPx(4));
            layout.addView(hintView);

            final List<JSObject> displayedPreviews = new ArrayList<>();
            displayedPreviews.addAll(previews.subList(0, Math.min(MAX_VISIBLE_PICKER_ITEMS, previews.size())));
            updateTruncationHint(hintView, displayedPreviews.size(), previews.size());

            final ArrayAdapter<String> adapter = new ArrayAdapter<>(
                activity,
                android.R.layout.simple_list_item_1,
                previewLabels(displayedPreviews)
            );

            ListView listView = new ListView(activity);
            listView.setAdapter(adapter);
            LinearLayout.LayoutParams listParams = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dpToPx(250));
            listView.setLayoutParams(listParams);
            layout.addView(listView);

            final boolean[] transitioningToSelection = { false };

            builder.setView(layout);
            builder.setNegativeButton("Cancel", (dialog, which) -> {
                safeDismissInterface(dialog);
                isShowing = false;
            });

            AlertDialog dialog = builder.create();
            dialog.setOnDismissListener((d) -> {
                if (!transitioningToSelection[0]) {
                    isShowing = false;
                }
            });

            searchField.addTextChangedListener(
                new TextWatcher() {
                    @Override
                    public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

                    @Override
                    public void onTextChanged(CharSequence s, int start, int before, int count) {}

                    @Override
                    public void afterTextChanged(Editable s) {
                        String query = s == null ? "" : s.toString().trim().toLowerCase(Locale.ROOT);
                        displayedPreviews.clear();

                        int totalMatches = 0;
                        for (JSObject preview : previews) {
                            if (previewLabel(preview).toLowerCase(Locale.ROOT).contains(query)) {
                                totalMatches++;
                                if (displayedPreviews.size() < MAX_VISIBLE_PICKER_ITEMS) {
                                    displayedPreviews.add(preview);
                                }
                            }
                        }

                        updateTruncationHint(hintView, displayedPreviews.size(), totalMatches);
                        adapter.clear();
                        adapter.addAll(previewLabels(displayedPreviews));
                        adapter.notifyDataSetChanged();
                    }
                }
            );

            listView.setOnItemClickListener((parent, view, position, id) -> {
                if (position < 0 || position >= displayedPreviews.size()) {
                    return;
                }
                JSObject selectedPreview = displayedPreviews.get(position);
                String previewId = selectedPreview.optString("id", "");
                transitioningToSelection[0] = true;
                safeDismiss(dialog);
                selectPreview(previewId);
            });

            safeShow(dialog);
        } catch (Exception e) {
            logger.error("Error presenting preview picker: " + e.getMessage());
            isShowing = false;
        }
    }

    private List<String> previewLabels(List<JSObject> previews) {
        List<String> labels = new ArrayList<>();
        for (JSObject preview : previews) {
            labels.add(previewLabel(preview));
        }
        return labels;
    }

    private void selectPreview(String previewId) {
        new Thread(() -> {
            String errorMessage = null;
            try {
                if (!plugin.setPreviewFromShakeMenu(previewId)) {
                    errorMessage = "Could not switch preview.";
                }
            } catch (Exception e) {
                logger.error("Error switching preview: " + e.getMessage());
                errorMessage = "Error switching preview: " + e.getMessage();
            }
            final String finalErrorMessage = errorMessage;
            if (finalErrorMessage != null) {
                runOnUiThreadIfValid(() -> showError(finalErrorMessage));
            } else {
                isShowing = false;
            }
        }).start();
    }

    private void showConfiguredDefaultMenu() {
        runOnUiThreadIfValid(() -> {
            try {
                String appName = activity.getPackageManager().getApplicationLabel(activity.getApplicationInfo()).toString();
                String title = "Preview " + appName + " Menu";
                String message = "What would you like to do?";
                String okButtonTitle = "Go Home";
                String reloadButtonTitle = "Reload app";
                String cancelButtonTitle = "Close menu";

                CapgoUpdater updater = plugin.implementation;
                Bridge bridge = activity.getBridge();

                AlertDialog.Builder builder = new AlertDialog.Builder(activity);
                builder.setTitle(title);
                builder.setMessage(message);

                // Go Home button
                builder.setPositiveButton(
                    okButtonTitle,
                    new DialogInterface.OnClickListener() {
                        public void onClick(DialogInterface dialog, int id) {
                            try {
                                BundleInfo current = updater.getCurrentBundle();
                                logger.info("Current bundle: " + current.toString());

                                BundleInfo next = updater.getNextBundle();
                                logger.info("Next bundle: " + (next != null ? next.toString() : "null"));

                                if (next != null && !next.isBuiltin()) {
                                    logger.info("Setting bundle to: " + next.toString());
                                    // A pending bundle below the native version floor is rejected: fall back to builtin.
                                    if (!Boolean.TRUE.equals(updater.set(next))) {
                                        logger.warn("Cannot activate " + next.toString() + ", resetting to builtin");
                                        updater.reset();
                                    }
                                    String path = updater.getCurrentBundlePath();
                                    logger.info("Setting server path: " + path);
                                    if (updater.isUsingBuiltin()) {
                                        bridge.setServerAssetPath(path);
                                    } else {
                                        bridge.setServerBasePath(path);
                                    }
                                } else {
                                    logger.info("Resetting to builtin");
                                    updater.reset();
                                    String path = updater.getCurrentBundlePath();
                                    bridge.setServerAssetPath(path);
                                }

                                try {
                                    updater.delete(current.getId());
                                } catch (Exception err) {
                                    logger.warn("Cannot delete version " + current.getId() + ": " + err.getMessage());
                                }

                                logger.info("Reload app done");
                            } catch (Exception e) {
                                logger.error("Error in Go Home action: " + e.getMessage());
                            } finally {
                                safeDismissInterface(dialog);
                                isShowing = false;
                            }
                        }
                    }
                );

                // Reload button
                builder.setNeutralButton(
                    reloadButtonTitle,
                    new DialogInterface.OnClickListener() {
                        public void onClick(DialogInterface dialog, int id) {
                            try {
                                logger.info("Reloading webview");
                                String pathHot = updater.getCurrentBundlePath();
                                bridge.setServerBasePath(pathHot);
                                runOnUiThreadIfValid(() -> {
                                    if (bridge.getWebView() != null) {
                                        bridge.getWebView().reload();
                                    }
                                });
                            } catch (Exception e) {
                                logger.error("Error in Reload action: " + e.getMessage());
                            } finally {
                                safeDismissInterface(dialog);
                                isShowing = false;
                            }
                        }
                    }
                );

                // Cancel button
                builder.setNegativeButton(
                    cancelButtonTitle,
                    new DialogInterface.OnClickListener() {
                        public void onClick(DialogInterface dialog, int id) {
                            logger.info("Shake menu cancelled");
                            safeDismissInterface(dialog);
                            isShowing = false;
                        }
                    }
                );

                AlertDialog dialog = builder.create();
                dialog.setOnDismissListener((dialogInterface) -> isShowing = false);
                safeShow(dialog);
            } catch (Exception e) {
                logger.error("Error showing shake menu: " + e.getMessage());
                isShowing = false;
            }
        });
    }

    private void showChannelSelector() {
        runOnUiThreadIfValid(() -> {
            try {
                // Show loading dialog
                AlertDialog.Builder loadingBuilder = new AlertDialog.Builder(activity);
                loadingBuilder.setTitle("Loading Channels...");
                loadingBuilder.setCancelable(true);

                ProgressBar progressBar = new ProgressBar(activity);
                progressBar.setIndeterminate(true);
                int padding = dpToPx(20);
                progressBar.setPadding(padding, padding, padding, padding);
                loadingBuilder.setView(progressBar);

                final boolean[] didCancel = { false };

                loadingBuilder.setNegativeButton("Cancel", (dialog, which) -> {
                    didCancel[0] = true;
                    safeDismissInterface(dialog);
                    isShowing = false;
                });

                AlertDialog loadingDialog = loadingBuilder.create();
                loadingDialog.setOnCancelListener((d) -> {
                    didCancel[0] = true;
                    isShowing = false;
                });
                loadingDialog.setOnDismissListener((d) -> {
                    if (didCancel[0]) {
                        isShowing = false;
                    }
                });
                if (!safeShow(loadingDialog)) {
                    return;
                }

                // Fetch channels in background
                new Thread(() -> {
                    final CapgoUpdater updater = plugin.implementation;
                    updater.listChannels((res) -> {
                        runOnUiThreadIfValid(() -> {
                            safeDismiss(loadingDialog);

                            if (didCancel[0]) {
                                return;
                            }

                            if (res == null) {
                                showError("Failed to load channels: unknown error");
                                return;
                            }

                            Object errorObj = res.get("error");
                            if (errorObj != null) {
                                Object messageObj = res.get("message");
                                String message = messageObj != null ? messageObj.toString() : errorObj.toString();
                                showError("Failed to load channels: " + message);
                                return;
                            }

                            Object channelsObj = res.get("channels");
                            if (!(channelsObj instanceof List)) {
                                showError("No channels available for self-assignment");
                                return;
                            }

                            List<?> channelsRaw = (List<?>) channelsObj;
                            List<Map<String, Object>> channels = toChannelList(channelsRaw);

                            if (channels.isEmpty()) {
                                showError("No channels available for self-assignment");
                                return;
                            }

                            presentChannelPicker(channels);
                        });
                    });
                }).start();
            } catch (Exception e) {
                logger.error("Error showing channel selector: " + e.getMessage());
                isShowing = false;
            }
        });
    }

    private List<Map<String, Object>> toChannelList(List<?> channelsRaw) {
        List<Map<String, Object>> channels = new ArrayList<>();
        for (Object item : channelsRaw) {
            if (!(item instanceof Map<?, ?> rawMap)) {
                continue;
            }

            Map<String, Object> channel = new java.util.HashMap<>();
            for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
                if (entry.getKey() instanceof String key) {
                    channel.put(key, entry.getValue());
                }
            }

            if (!channel.isEmpty()) {
                channels.add(channel);
            }
        }
        return channels;
    }

    private void presentChannelPicker(List<Map<String, Object>> channels) {
        if (!isActivityValid()) {
            isShowing = false;
            return;
        }
        try {
            AlertDialog.Builder builder = new AlertDialog.Builder(activity);
            builder.setTitle("Select Channel");

            // Create custom layout with search and channel list
            LinearLayout layout = new LinearLayout(activity);
            layout.setOrientation(LinearLayout.VERTICAL);
            int padding = dpToPx(16);
            layout.setPadding(padding, padding, padding, padding);

            // Search field
            EditText searchField = new EditText(activity);
            searchField.setHint("Search channels...");
            searchField.setSingleLine(true);
            layout.addView(searchField);

            TextView hintView = new TextView(activity);
            hintView.setPadding(0, dpToPx(4), 0, dpToPx(4));
            layout.addView(hintView);

            // Create list of channel names
            List<String> allChannelNames = new ArrayList<>();
            for (Map<String, Object> channel : channels) {
                Object nameObj = channel.get("name");
                if (nameObj instanceof String) {
                    allChannelNames.add((String) nameObj);
                }
            }

            // Displayed channels (first 5 by default)
            final List<String> displayedChannels = new ArrayList<>();
            displayedChannels.addAll(allChannelNames.subList(0, Math.min(MAX_VISIBLE_PICKER_ITEMS, allChannelNames.size())));
            updateTruncationHint(hintView, displayedChannels.size(), allChannelNames.size());

            final ArrayAdapter<String> adapter = new ArrayAdapter<>(activity, android.R.layout.simple_list_item_1, displayedChannels);

            ListView listView = new ListView(activity);
            listView.setAdapter(adapter);

            // Set fixed height for list (about 5 items)
            LinearLayout.LayoutParams listParams = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dpToPx(250));
            listView.setLayoutParams(listParams);
            layout.addView(listView);

            final boolean[] transitioningToSelection = { false };

            builder.setView(layout);
            builder.setNegativeButton("Cancel", (dialog, which) -> {
                safeDismissInterface(dialog);
                isShowing = false;
            });

            AlertDialog dialog = builder.create();
            dialog.setOnDismissListener((d) -> {
                if (!transitioningToSelection[0]) {
                    isShowing = false;
                }
            });

            // Search filter
            searchField.addTextChangedListener(
                new TextWatcher() {
                    @Override
                    public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

                    @Override
                    public void onTextChanged(CharSequence s, int start, int before, int count) {}

                    @Override
                    public void afterTextChanged(Editable s) {
                        String query = s == null ? "" : s.toString().trim().toLowerCase(Locale.ROOT);
                        displayedChannels.clear();

                        int totalMatches = 0;
                        for (String name : allChannelNames) {
                            if (name.toLowerCase(Locale.ROOT).contains(query)) {
                                totalMatches++;
                                if (displayedChannels.size() < MAX_VISIBLE_PICKER_ITEMS) {
                                    displayedChannels.add(name);
                                }
                            }
                        }

                        updateTruncationHint(hintView, displayedChannels.size(), totalMatches);
                        adapter.notifyDataSetChanged();
                    }
                }
            );

            // Channel selection
            listView.setOnItemClickListener((parent, view, position, id) -> {
                if (position < 0 || position >= displayedChannels.size()) {
                    return;
                }
                String selectedChannel = displayedChannels.get(position);
                transitioningToSelection[0] = true;
                safeDismiss(dialog);
                selectChannel(selectedChannel);
            });

            safeShow(dialog);
        } catch (Exception e) {
            logger.error("Error presenting channel picker: " + e.getMessage());
            isShowing = false;
        }
    }

    private void selectChannel(String channelName) {
        runOnUiThreadIfValid(() -> {
            try {
                // Show progress dialog
                AlertDialog.Builder progressBuilder = new AlertDialog.Builder(activity);
                progressBuilder.setTitle("Switching to " + channelName);
                progressBuilder.setMessage("Setting channel...");
                progressBuilder.setCancelable(false);

                ProgressBar progressBar = new ProgressBar(activity);
                progressBar.setIndeterminate(true);
                int padding = dpToPx(20);
                progressBar.setPadding(padding, padding, padding, padding);
                progressBuilder.setView(progressBar);

                AlertDialog progressDialog = progressBuilder.create();
                if (!safeShow(progressDialog)) {
                    return;
                }

                new Thread(() -> {
                    final CapgoUpdater updater = plugin.implementation;
                    final String configDefaultChannel = CapacitorUpdaterPlugin.trimmedOrEmpty(
                        plugin.getConfig().getString("defaultChannel", "")
                    );

                    // Set the channel - respect plugin's allowSetDefaultChannel config
                    updater.setChannel(
                        channelName,
                        plugin.editPrefs(),
                        "CapacitorUpdater.defaultChannel",
                        plugin.allowSetDefaultChannel,
                        configDefaultChannel,
                        (setRes) -> {
                            if (setRes == null) {
                                runOnUiThreadIfValid(() -> {
                                    safeDismiss(progressDialog);
                                    showError("Failed to set channel: unknown error");
                                });
                                return;
                            }

                            Object errorObj = setRes.get("error");
                            if (errorObj != null) {
                                Object messageObj = setRes.get("message");
                                String message = messageObj != null ? messageObj.toString() : errorObj.toString();
                                runOnUiThreadIfValid(() -> {
                                    safeDismiss(progressDialog);
                                    showError("Failed to set channel: " + message);
                                });
                                return;
                            }

                            // Update progress message
                            runOnUiThreadIfValid(() -> {
                                if (progressDialog.isShowing()) {
                                    progressDialog.setMessage("Checking for updates...");
                                }
                            });

                            // Check for updates
                            String updateUrlStr = plugin.getUpdateUrl();
                            if (updateUrlStr == null || updateUrlStr.isEmpty()) {
                                updateUrlStr = "https://plugin.capgo.app/updates";
                            }

                            final String finalUpdateUrlStr = updateUrlStr;
                            updater.getLatest(finalUpdateUrlStr, channelName, (latestRes) -> {
                                if (latestRes == null) {
                                    runOnUiThreadIfValid(() -> {
                                        safeDismiss(progressDialog);
                                        showInfo("Channel Updated", "Channel set to " + channelName + ", but checking for updates failed.");
                                    });
                                    return;
                                }

                                String latestError = getString(latestRes, "error");
                                String latestKind = getString(latestRes, "kind");
                                String latestMessage = getString(latestRes, "message");

                                String detail =
                                    latestMessage != null && !latestMessage.isEmpty()
                                        ? latestMessage
                                        : latestError != null && !latestError.isEmpty()
                                          ? latestError
                                          : latestKind != null && !latestKind.isEmpty()
                                            ? latestKind
                                            : "server did not provide a message";

                                // Handle update errors first (before "no new version" check)
                                if (
                                    "failed".equals(latestKind) ||
                                    (latestError != null &&
                                        !latestError.isEmpty() &&
                                        !"up_to_date".equals(latestKind) &&
                                        !"blocked".equals(latestKind))
                                ) {
                                    runOnUiThreadIfValid(() -> {
                                        safeDismiss(progressDialog);
                                        showError("Channel set to " + channelName + ". Update check failed: " + detail);
                                    });
                                    return;
                                }

                                if ("blocked".equals(latestKind)) {
                                    runOnUiThreadIfValid(() -> {
                                        safeDismiss(progressDialog);
                                        showError("Channel set to " + channelName + ". Update check blocked: " + detail);
                                    });
                                    return;
                                }

                                String latestUrl = getString(latestRes, "url");

                                Object manifestObj = latestRes.get("manifest");
                                JSONArray manifestArray = null;
                                if (manifestObj instanceof JSONArray) {
                                    manifestArray = (JSONArray) manifestObj;
                                } else if (manifestObj instanceof List) {
                                    manifestArray = new JSONArray((List<?>) manifestObj);
                                }
                                final boolean hasManifest = manifestArray != null && manifestArray.length() > 0;

                                // Check if there's an actual update available. A manifest-only
                                // response legitimately has no URL (the files come from the
                                // manifest, not a zip), so only report "already on latest" when
                                // the URL is empty AND there is no manifest to download from.
                                if ("up_to_date".equals(latestKind) || ((latestUrl == null || latestUrl.isEmpty()) && !hasManifest)) {
                                    runOnUiThreadIfValid(() -> {
                                        safeDismiss(progressDialog);
                                        showSuccess("Channel set to " + channelName + ". Already on latest version.");
                                    });
                                    return;
                                }

                                String version = getString(latestRes, "version");
                                if (version == null || version.isEmpty()) {
                                    runOnUiThreadIfValid(() -> {
                                        safeDismiss(progressDialog);
                                        showError("Channel set to " + channelName + ". Update check failed: missing version.");
                                    });
                                    return;
                                }

                                // Update message
                                final String versionForUi = version;
                                runOnUiThreadIfValid(() -> {
                                    if (progressDialog.isShowing()) {
                                        progressDialog.setMessage("Downloading update " + versionForUi + "...");
                                    }
                                });

                                String sessionKey = getString(latestRes, "sessionKey");
                                String checksum = getString(latestRes, "checksum");

                                // A manifest-only response has no zip URL; downloadManifest
                                // tolerates the placeholder URL the plugin already uses.
                                final String downloadUrl =
                                    latestUrl == null || latestUrl.isEmpty() ? "https://404.capgo.app/no.zip" : latestUrl;

                                // Download the update
                                try {
                                    BundleInfo bundle;
                                    if (hasManifest) {
                                        bundle = updater.downloadManifest(
                                            downloadUrl,
                                            versionForUi,
                                            sessionKey != null ? sessionKey : "",
                                            checksum != null ? checksum : "",
                                            manifestArray
                                        );
                                    } else {
                                        bundle = updater.download(
                                            downloadUrl,
                                            versionForUi,
                                            sessionKey != null ? sessionKey : "",
                                            checksum != null ? checksum : ""
                                        );
                                    }

                                    // Set as next bundle and verify return value
                                    if (bundle == null || bundle.isErrorStatus() || !updater.setNextBundle(bundle.getId())) {
                                        runOnUiThreadIfValid(() -> {
                                            safeDismiss(progressDialog);
                                            showError("Failed to queue downloaded update " + versionForUi + ".");
                                        });
                                        return;
                                    }

                                    final BundleInfo downloadedBundle = bundle;
                                    runOnUiThreadIfValid(() -> {
                                        safeDismiss(progressDialog);
                                        showSuccessWithReload("Update downloaded! Reload to apply version " + versionForUi + "?", () -> {
                                            new Thread(() -> {
                                                boolean applied = false;
                                                String applyError = null;
                                                try {
                                                    applied = plugin.applyBundleFromShakeMenu(downloadedBundle);
                                                    if (!applied) {
                                                        applyError = "Failed to apply update version " + versionForUi + ".";
                                                    }
                                                } catch (Exception e) {
                                                    logger.error("Error applying bundle before reload: " + e.getMessage());
                                                    applyError = "Error applying update version " + versionForUi + ": " + e.getMessage();
                                                }
                                                if (!applied) {
                                                    final String finalError = applyError;
                                                    runOnUiThreadIfValid(() -> showError(finalError));
                                                } else {
                                                    isShowing = false;
                                                }
                                            }).start();
                                        });
                                    });
                                } catch (Exception e) {
                                    runOnUiThreadIfValid(() -> {
                                        safeDismiss(progressDialog);
                                        showError("Failed to download update: " + e.getMessage());
                                    });
                                }
                            });
                        }
                    );
                }).start();
            } catch (Exception e) {
                logger.error("Error selecting channel: " + e.getMessage());
                isShowing = false;
            }
        });
    }

    private void showError(String message) {
        logger.error(message);
        if (!isActivityValid()) {
            isShowing = false;
            return;
        }
        AlertDialog dialog = new AlertDialog.Builder(activity)
            .setTitle("Error")
            .setMessage(message)
            .setPositiveButton("OK", (d, w) -> {
                safeDismissInterface(d);
                isShowing = false;
            })
            .setOnDismissListener((d) -> isShowing = false)
            .create();
        safeShow(dialog);
    }

    private void showInfo(String title, String message) {
        logger.warn(message);
        if (!isActivityValid()) {
            isShowing = false;
            return;
        }
        AlertDialog dialog = new AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("OK", (d, w) -> {
                safeDismissInterface(d);
                isShowing = false;
            })
            .setOnDismissListener((d) -> isShowing = false)
            .create();
        safeShow(dialog);
    }

    private void showSuccess(String message) {
        logger.info(message);
        if (!isActivityValid()) {
            isShowing = false;
            return;
        }
        AlertDialog dialog = new AlertDialog.Builder(activity)
            .setTitle("Success")
            .setMessage(message)
            .setPositiveButton("OK", (d, w) -> {
                safeDismissInterface(d);
                isShowing = false;
            })
            .setOnDismissListener((d) -> isShowing = false)
            .create();
        safeShow(dialog);
    }

    private void showSuccessWithReload(String message, Runnable onReload) {
        logger.info(message);
        if (!isActivityValid()) {
            isShowing = false;
            return;
        }
        final boolean[] reloading = { false };
        AlertDialog dialog = new AlertDialog.Builder(activity)
            .setTitle("Update Ready")
            .setMessage(message)
            .setPositiveButton("Reload Now", (d, w) -> {
                reloading[0] = true;
                safeDismissInterface(d);
                if (onReload != null) {
                    onReload.run();
                } else {
                    isShowing = false;
                }
            })
            .setNegativeButton("Later", (d, w) -> {
                safeDismissInterface(d);
                isShowing = false;
            })
            .setOnDismissListener((d) -> {
                if (!reloading[0]) {
                    isShowing = false;
                }
            })
            .create();
        safeShow(dialog);
    }

    private String getString(Map<String, Object> map, String key) {
        Object value = map.get(key);
        return value != null ? value.toString() : null;
    }

    private int dpToPx(int dp) {
        float density = activity.getResources().getDisplayMetrics().density;
        return Math.round(dp * density);
    }
}
