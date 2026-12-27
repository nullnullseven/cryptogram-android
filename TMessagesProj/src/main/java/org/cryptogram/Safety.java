package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.provider.Settings;
import android.view.View;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import org.telegram.ui.PasscodeActivity;
import org.telegram.ui.PrivacyControlActivity;
import org.telegram.ui.SessionsActivity;
import org.telegram.ui.TwoStepVerificationActivity;
import org.telegram.ui.TwoStepVerificationSetupActivity;

import java.util.ArrayList;
import java.util.List;

/** What protects the account and the phone, at a glance; a tap opens the setting itself. Changes nothing. Never opens under the spare passcode. */
public class Safety extends UniversalFragment {

    private static final int CLOUD = 1, NUMBER = 2, DEVICES = 3, CODE = 4, SCREEN = 5, USB = 6, COPY = 7;
    private static final int WAITING = 0, GOOD = 1, WARNING = 2, UNKNOWN = 3;

    private TL_account.Password password;
    private int cloud, number, devices, others;

    @Override
    public boolean onFragmentCreate() {
        return !Duress.isActive() && super.onFragmentCreate();
    }

    @Override
    public View createView(Context context) {
        final View view = super.createView(context);
        listView.setSections();
        return view;
    }

    /** Also after coming back from a setting. */
    @Override
    public void onResume() {
        super.onResume();
        ask(new TL_account.getPassword(), answer -> {
            password = answer instanceof TL_account.Password ? (TL_account.Password) answer : null;
            cloud = password == null ? UNKNOWN : password.has_password ? GOOD : WARNING;
        });
        final TL_account.getPrivacy phone = new TL_account.getPrivacy();
        phone.key = new TLRPC.TL_inputPrivacyKeyPhoneNumber();
        ask(phone, answer -> number = !(answer instanceof TL_account.privacyRules) ? UNKNOWN : seenByAll(((TL_account.privacyRules) answer).rules) ? WARNING : GOOD);
        ask(new TL_account.getAuthorizations(), answer -> {
            others = 0;
            if (answer instanceof TL_account.authorizations) {
                for (TLRPC.TL_authorization one : ((TL_account.authorizations) answer).authorizations) {
                    others += one.current ? 0 : 1;
                }
                devices = others == 0 ? GOOD : WARNING;
            } else {
                devices = UNKNOWN;
            }
        });
        update();
    }

    /** Without any rule Telegram shows it to nobody. */
    static boolean seenByAll(List<TLRPC.PrivacyRule> rules) {
        for (TLRPC.PrivacyRule rule : rules) {
            if (rule instanceof TLRPC.TL_privacyValueAllowAll) {
                return true;
            }
        }
        return false;
    }

    private void ask(TLObject request, Utilities.Callback<TLObject> done) {
        ConnectionsManager.getInstance(currentAccount).sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            done.run(error == null ? response : null);
            update();
        }), ConnectionsManager.RequestFlagFailOnServerErrors);
    }

    private void update() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    @Override
    protected CharSequence getTitle() {
        return t("safety.title");
    }

    private static UItem item(int id, String name, int state, String good, String warning) {
        return UItem.asButton(id, (state == GOOD ? "✅ " : state == WARNING ? "⚠️ " : "❔ ") + name,
                state == GOOD ? good : state == WARNING ? warning : state == WAITING ? "…" : t("safety.unknown"));
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        final String yes = t("safety.yes"), no = t("safety.no"), on = t("safety.on"), off = t("safety.off");
        items.add(UItem.asHeader(t("safety.account")));
        items.add(item(CLOUD, t("safety.cloud"), cloud, yes, no));
        items.add(item(NUMBER, t("safety.number"), number, t("safety.hidden"), t("safety.all")));
        items.add(item(DEVICES, t("safety.devices"), devices, no, String.valueOf(others)));
        items.add(UItem.asShadow(t("safety.accountNote")));
        items.add(UItem.asHeader(t("safety.phone")));
        items.add(item(CODE, t("safety.code"), SharedConfig.passcodeHash.length() > 0 ? GOOD : WARNING, yes, no));
        final KeyguardManager keyguard = (KeyguardManager) ApplicationLoader.applicationContext.getSystemService(Context.KEYGUARD_SERVICE);
        items.add(item(SCREEN, t("safety.screen"), keyguard == null ? UNKNOWN : keyguard.isDeviceSecure() ? GOOD : WARNING, yes, no));
        items.add(item(USB, t("safety.usb"), usb(), off, on));
        final long last = Backups.lastTime(currentAccount);
        items.add(item(COPY, t("safety.copy"), Backups.secret(currentAccount) != null && last != 0 ? GOOD : WARNING, last == 0 ? "" : LocaleController.formatDateAudio(last / 1000, true), no));
        items.add(UItem.asShadow(t("safety.phoneNote")));
    }

    private static int usb() {
        try {
            return Settings.Global.getInt(ApplicationLoader.applicationContext.getContentResolver(), Settings.Global.ADB_ENABLED, 0) == 0 ? GOOD : WARNING;
        } catch (Throwable e) {
            FileLog.e(e);
            return UNKNOWN;
        }
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        switch (item.id) {
            case CLOUD:
                if (password == null) {
                    break;
                }
                TwoStepVerificationActivity.initPasswordNewAlgo(password);
                if (password.has_password) {
                    final TwoStepVerificationActivity screen = new TwoStepVerificationActivity();
                    screen.setPassword(password);
                    presentFragment(screen);
                } else {
                    final boolean unconfirmed = password.email_unconfirmed_pattern != null && !password.email_unconfirmed_pattern.isEmpty();
                    presentFragment(new TwoStepVerificationSetupActivity(unconfirmed ? TwoStepVerificationSetupActivity.TYPE_EMAIL_CONFIRM : TwoStepVerificationSetupActivity.TYPE_INTRO, password));
                }
                break;
            case NUMBER:
                presentFragment(new PrivacyControlActivity(ContactsController.PRIVACY_RULES_TYPE_PHONE, true));
                break;
            case DEVICES:
                presentFragment(new SessionsActivity(SessionsActivity.TYPE_DEVICES));
                break;
            case CODE:
                presentFragment(PasscodeActivity.determineOpenFragment());
                break;
            case SCREEN:
                open(Settings.ACTION_SECURITY_SETTINGS);
                break;
            case USB:
                open(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
                break;
            case COPY:
                presentFragment(new BackupActivity());
                break;
        }
    }

    private void open(String settings) {
        try {
            getParentActivity().startActivity(new Intent(settings));
        } catch (Exception e) {
            FileLog.e(e); // the developer settings are not opened while they are hidden
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}
