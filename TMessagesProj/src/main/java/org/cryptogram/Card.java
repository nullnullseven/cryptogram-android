package org.cryptogram;

import static org.cryptogram.Lang.t;
import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;

import com.google.zxing.EncodeHintType;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.TelegramQRCodeWriter;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.PrivacyControlActivity;

import java.util.ArrayList;
import java.util.HashMap;

public class Card extends Shown {

    private static final int LEFT = 1, SEND = 2, FRESH = 3, NUMBER = 4;

    private final Runnable tick = this::tick;
    private FrameLayout frame;
    private ImageView picture;
    private TLRPC.TL_exportedContactToken link;
    private boolean asking;
    private int number;

    @Override
    public boolean onFragmentCreate() {
        return !Duress.isActive() && super.onFragmentCreate();
    }

    @Override
    public View createView(Context context) {
        picture = new ImageView(context);
        picture.setBackgroundColor(0xffffffff);
        picture.setPadding(dp(12), dp(12), dp(12), dp(12));
        frame = new FrameLayout(context);
        frame.addView(picture, LayoutHelper.createFrame(224, 224, Gravity.CENTER, 0, 16, 0, 16));
        final View view = super.createView(context);
        listView.setSections();
        if (link == null) {
            fresh();
        } else {
            draw();
        }
        return view;
    }

    @Override
    public void onResume() {
        super.onResume();
        final TL_account.getPrivacy request = new TL_account.getPrivacy();
        request.key = new TLRPC.TL_inputPrivacyKeyPhoneNumber();
        getConnectionsManager().sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            number = response instanceof TL_account.privacyRules ? Safety.who(((TL_account.privacyRules) response).rules) : -1;
            update();
        }));
        tick();
    }

    @Override
    public void onPause() {
        AndroidUtilities.cancelRunOnUIThread(tick);
        super.onPause();
    }

    private void tick() {
        AndroidUtilities.cancelRunOnUIThread(tick);
        update();
        if (left() > 0) {
            AndroidUtilities.runOnUIThread(tick, 1000);
        }
    }

    private int left() {
        return link == null ? 0 : Math.max(0, link.expires - getConnectionsManager().getCurrentTime());
    }

    private void fresh() {
        if (asking || Duress.isActive()) {
            return;
        }
        asking = true;
        update();
        getConnectionsManager().sendRequest(new TLRPC.TL_contacts_exportContactToken(), (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            asking = false;
            link = response instanceof TLRPC.TL_exportedContactToken ? (TLRPC.TL_exportedContactToken) response : null;
            draw();
            tick();
        }));
    }

    private void draw() {
        Bitmap code = null;
        if (link != null) {
            try {
                final HashMap<EncodeHintType, Object> hints = new HashMap<>();
                hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
                hints.put(EncodeHintType.MARGIN, 0);
                code = new TelegramQRCodeWriter().encode(link.url, 768, 768, hints, null);
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
        picture.setImageBitmap(code);
    }

    private void update() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    @Override
    protected CharSequence getTitle() {
        return t("card.title");
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        if (Duress.isActive()) {
            return;
        }
        final int left = left();
        if (left > 0) {
            items.add(UItem.asCustom(frame));
            items.add(UItem.asButton(LEFT, t("card.left"), AndroidUtilities.formatFullDuration(left)));
            items.add(UItem.asButton(SEND, t("card.send")).accent());
        }
        if (!asking) {
            items.add(UItem.asButton(FRESH, t("card.fresh")).accent());
        }
        items.add(UItem.asShadow(t(asking ? "card.wait" : link == null ? "card.failed" : left > 0 ? "card.note" : "card.over")));
        items.add(UItem.asHeader(t("card.sees")));
        items.add(Safety.item(NUMBER, t("safety.number"), number));
        items.add(UItem.asShadow(t("card.seesNote")));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == FRESH) {
            fresh();
        } else if (item.id == SEND && left() > 0) {
            try {
                final Intent intent = new Intent(Intent.ACTION_SEND);
                intent.setType("text/plain");
                intent.putExtra(Intent.EXTRA_TEXT, link.url);
                getParentActivity().startActivity(Intent.createChooser(intent, t("card.send")));
            } catch (Exception e) {
                FileLog.e(e);
            }
        } else if (item.id == NUMBER) {
            presentFragment(new PrivacyControlActivity(ContactsController.PRIVACY_RULES_TYPE_PHONE, true));
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}
