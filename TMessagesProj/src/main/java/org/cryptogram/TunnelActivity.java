package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.view.View;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

/** The tunnel: a config in, a switch, and whether it works. Never opens under the spare passcode, never shows a key. */
public class TunnelActivity extends UniversalFragment {

    private static final int ON = 1, PASTE = 2, FILE = 3, REMOVE = 4, SERVER = 5;
    private static final int REQUEST = 4231;

    private final Runnable tick = this::tick;
    private String about;

    @Override
    public boolean onFragmentCreate() {
        about = Tunnel.hasConfig() ? Tunnel.about() : null;
        return !Duress.isActive() && super.onFragmentCreate();
    }

    @Override
    public View createView(Context context) {
        final View view = super.createView(context);
        listView.setSections();
        return view;
    }

    @Override
    public void onResume() {
        super.onResume();
        tick();
    }

    @Override
    public void onPause() {
        super.onPause();
        AndroidUtilities.cancelRunOnUIThread(tick);
    }

    private void tick() {
        AndroidUtilities.cancelRunOnUIThread(tick);
        update();
        AndroidUtilities.runOnUIThread(tick, 2000);
    }

    private void update() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    @Override
    protected CharSequence getTitle() {
        return "WireGuard / AmneziaWG";
    }

    private String state() {
        if (!Tunnel.isOn()) {
            return t("wg.off");
        }
        final String trouble = Tunnel.trouble();
        if (trouble != null) {
            return t(trouble.startsWith("server|") ? "wg.noServer" : trouble.startsWith("unreadable|") ? "wg.unreadable" : "wg.broken");
        }
        final int state = ConnectionsManager.getInstance(currentAccount).getConnectionState();
        if (Tunnel.age() < 0) {
            return t("wg.wait");
        }
        return t(state == ConnectionsManager.ConnectionStateConnected || state == ConnectionsManager.ConnectionStateUpdating ? "wg.works" : "wg.half");
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        final boolean has = Tunnel.hasConfig();
        if (has) {
            items.add(UItem.asCheck(ON, t("wg.on")).setChecked(Tunnel.isOn()));
            if (about != null && about.startsWith("ok|")) {
                final String[] parts = about.split("\\|", 4);
                items.add(UItem.asButton(SERVER, "awg".equals(parts[1]) ? "AmneziaWG" : "WireGuard", parts[3]));
            }
            items.add(UItem.asShadow(state()));
        }
        items.add(UItem.asButton(PASTE, t("wg.paste")));
        items.add(UItem.asButton(FILE, t("wg.file")));
        if (has) {
            items.add(UItem.asButton(REMOVE, t("wg.remove")).red());
        }
        items.add(UItem.asShadow(t("wg.about") + "\n\n" + t("wg.trust") + "\n\n" + t("wg.past")));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        switch (item.id) {
            case ON:
                Tunnel.setOn(!Tunnel.isOn());
                update();
                break;
            case PASTE:
                paste();
                break;
            case FILE:
                try {
                    startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQUEST);
                } catch (Exception e) {
                    FileLog.e(e);
                }
                break;
            case REMOVE:
                showDialog(new AlertDialog.Builder(getParentActivity())
                        .setTitle(t("wg.remove") + "?")
                        .setMessage(t("wg.removeText"))
                        .setPositiveButton(LocaleController.getString(R.string.Delete), (d, w) -> {
                            Tunnel.remove();
                            about = null;
                            update();
                        })
                        .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                        .create());
                break;
        }
    }

    private void paste() {
        final ClipboardManager clipboard = (ClipboardManager) ApplicationLoader.applicationContext.getSystemService(Context.CLIPBOARD_SERVICE);
        CharSequence text = null;
        try {
            final ClipData clip = clipboard.getPrimaryClip();
            text = clip == null || clip.getItemCount() == 0 ? null : clip.getItemAt(0).getText();
        } catch (Exception e) {
            FileLog.e(e);
        }
        if (text == null || text.length() == 0) {
            say(false, t("wg.empty"));
        } else if (add(text.toString(), "wg.cleared")) {
            try {
                if (Build.VERSION.SDK_INT >= 28) {
                    clipboard.clearPrimaryClip();
                } else {
                    clipboard.setPrimaryClip(ClipData.newPlainText("", ""));
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        final Uri uri = requestCode == REQUEST && resultCode == Activity.RESULT_OK && data != null ? data.getData() : null;
        if (uri == null) {
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            String text = null;
            try (InputStream in = ApplicationLoader.applicationContext.getContentResolver().openInputStream(uri)) {
                final ByteArrayOutputStream out = new ByteArrayOutputStream();
                final byte[] buffer = new byte[8192];
                for (int n; out.size() <= Tunnel.MAX && (n = in.read(buffer)) > 0; ) {
                    out.write(buffer, 0, n);
                }
                text = new String(out.toByteArray(), StandardCharsets.UTF_8);
            } catch (Exception e) {
                FileLog.e(e);
            }
            final String read = text;
            AndroidUtilities.runOnUIThread(() -> add(read, "wg.fileLeft"));
        });
    }

    private boolean add(String config, String after) {
        if (Duress.isActive() || isFinished) {
            return false;
        }
        final String wrong = Tunnel.save(config);
        if (wrong == null) {
            about = Tunnel.about();
            update();
            say(true, t(after));
            return true;
        }
        final String[] parts = wrong.split("\\|", 2);
        final String line = parts.length > 1 ? parts[1] : "";
        say(false, "missing".equals(parts[0]) ? t("wg.missing", line) : "value".equals(parts[0]) ? t("wg.value", line)
                : "unknown".equals(parts[0]) ? t("wg.unknown", line) : t("format".equals(parts[0]) ? "wg.format" : "wg.refused"));
        return false;
    }

    private void say(boolean good, String text) {
        if (BulletinFactory.canShowBulletin(this)) {
            BulletinFactory.of(this).createSimpleBulletin(good ? R.raw.done : R.raw.error, t(good ? "wg.added" : "wg.notAdded"), text).show();
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}
