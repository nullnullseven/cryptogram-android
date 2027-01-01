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
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.ui.ActionBar.AlertDialog;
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

public class Safety extends UniversalFragment {

    private static final int CLOUD = 1, NUMBER = 2, DEVICES = 3, CODE = 4, SCREEN = 5, USB = 6, COPY = 7, CALLS = 8, FIND = 9, KEYS = 10, FREQUENT = 11;
    static final int WAITING = 0, GOOD = 1, WARNING = 2, UNKNOWN = 3;

    private TL_account.Password password;
    static final int NOBODY = 1, CONTACTS = 2, EVERYBODY = 3;

    private int cloud, number, calls, find, devices, others, frequent;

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

    @Override
    public void onResume() {
        super.onResume();
        ask(new TL_account.getPassword(), answer -> {
            password = answer instanceof TL_account.Password ? (TL_account.Password) answer : null;
            cloud = password == null ? UNKNOWN : password.has_password ? GOOD : WARNING;
        });
        askWho(new TLRPC.TL_inputPrivacyKeyPhoneNumber(), who -> number = who);
        askWho(new TLRPC.TL_inputPrivacyKeyPhoneP2P(), who -> calls = who);
        askWho(new TLRPC.TL_inputPrivacyKeyAddedByPhone(), who -> find = who);
        final TLRPC.TL_contacts_getTopPeers top = new TLRPC.TL_contacts_getTopPeers();
        top.correspondents = true;
        top.limit = 1;
        ask(top, answer -> frequent = frequent(answer));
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

    static int frequent(TLObject answer) {
        return answer instanceof TLRPC.TL_contacts_topPeersDisabled ? GOOD : answer instanceof TLRPC.TL_contacts_topPeers ? WARNING : UNKNOWN;
    }

    private void askFrequent() {
        final AlertDialog.Builder builder = new AlertDialog.Builder(getContext()).setTitle(t("safety.frequent"))
                .setMessage(t("safety.frequentText", LocaleController.getString(R.string.SuggestContacts)));
        if (frequent == WARNING) {
            builder.setPositiveButton(LocaleController.getString(R.string.Disable), (dialog, which) -> {
                final TLRPC.TL_contacts_toggleTopPeers request = new TLRPC.TL_contacts_toggleTopPeers();
                request.enabled = false;
                ask(request, answer -> {
                    if (!(answer instanceof TLRPC.TL_boolTrue)) {
                        frequent = UNKNOWN;
                        return;
                    }
                    frequent = GOOD;
                    getUserConfig().suggestContacts = false;
                    getUserConfig().saveConfig(false);
                    getMediaDataController().clearTopPeers();
                });
            }).setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        } else {
            builder.setPositiveButton(LocaleController.getString(R.string.OK), null);
        }
        showDialog(builder.create());
    }

    static int who(List<TLRPC.PrivacyRule> rules) {
        int who = NOBODY;
        for (TLRPC.PrivacyRule rule : rules) {
            if (rule instanceof TLRPC.TL_privacyValueAllowAll) {
                return EVERYBODY;
            }
            if (rule instanceof TLRPC.TL_privacyValueAllowContacts) {
                who = CONTACTS;
            }
        }
        return who;
    }

    private void askWho(TLRPC.InputPrivacyKey key, Utilities.Callback<Integer> done) {
        final TL_account.getPrivacy request = new TL_account.getPrivacy();
        request.key = key;
        ask(request, answer -> done.run(answer instanceof TL_account.privacyRules ? who(((TL_account.privacyRules) answer).rules) : -1));
    }

    static UItem item(int id, String name, int who) {
        return item(id, name, who == 0 ? WAITING : who < 0 ? UNKNOWN : who == EVERYBODY ? WARNING : GOOD,
                who == CONTACTS ? t("safety.contacts") : t("safety.nobody"), t("safety.all"));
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
        items.add(item(NUMBER, t("safety.number"), number));
        if (number == NOBODY) {
            items.add(item(FIND, t("safety.find"), find));
        }
        items.add(item(CALLS, t("safety.calls"), calls));
        items.add(item(FREQUENT, t("safety.frequent"), frequent, no, yes));
        items.add(item(DEVICES, t("safety.devices"), devices, no, String.valueOf(others)));
        items.add(UItem.asShadow(t("safety.accountNote")));
        items.add(UItem.asHeader(t("safety.phone")));
        items.add(item(CODE, t("safety.code"), SharedConfig.passcodeHash.length() > 0 ? GOOD : WARNING, yes, no));
        final KeyguardManager keyguard = (KeyguardManager) ApplicationLoader.applicationContext.getSystemService(Context.KEYGUARD_SERVICE);
        items.add(item(SCREEN, t("safety.screen"), keyguard == null ? UNKNOWN : keyguard.isDeviceSecure() ? GOOD : WARNING, yes, no));
        items.add(item(KEYS, t("keys.title"), Keys.online(Keys.current()), t("keys.offline"), t("keys.online")));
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
            case FIND:
                presentFragment(new PrivacyControlActivity(ContactsController.PRIVACY_RULES_TYPE_PHONE, true));
                break;
            case CALLS:
                presentFragment(new PrivacyControlActivity(ContactsController.PRIVACY_RULES_TYPE_P2P, true));
                break;
            case FREQUENT:
                askFrequent();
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
            case KEYS:
                presentFragment(new Keys());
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
            FileLog.e(e);
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}
