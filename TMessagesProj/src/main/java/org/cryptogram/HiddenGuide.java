package org.cryptogram;

import static org.cryptogram.Lang.t;

import android.content.Context;
import android.view.View;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import org.telegram.ui.UsersSelectActivity;

import java.util.ArrayList;

public class HiddenGuide extends UniversalFragment {

    private static final int HIDE = 1;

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
    protected CharSequence getTitle() {
        return t("hide.title");
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asShadow(t("hide.what")));
        items.add(UItem.asButton(HIDE, R.drawable.msg_secret, t("hide.choose")).accent());
        items.add(UItem.asShadow(t("hide.how")));
        items.add(UItem.asHeader(t("hide.knowTitle")));
        items.add(UItem.asShadow(t("hide.know")));
    }

    static UsersSelectActivity select(int account, org.telegram.messenger.Utilities.Callback<ArrayList<Long>> done) {
        final UsersSelectActivity select = new UsersSelectActivity(true, new ArrayList<>(), 0);
        select.noChatTypes = true;
        select.allowSelf = false;
        select.customTitle = t("hide.choose");
        select.setDelegate((ids, flags) -> done.run(ids));
        return select;
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == HIDE) {
            Hidden.make(this, Hidden.CREATE, key -> presentFragment(select(currentAccount, ids -> {
                if (ids.isEmpty()) {
                    return;
                }
                Hidden.put(currentAccount, key, ids);
                AndroidUtilities.runOnUIThread(() -> Hidden.offer(this, key), 600);
            })));
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}
