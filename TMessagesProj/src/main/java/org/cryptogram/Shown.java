package org.cryptogram;

import android.view.Window;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FlagSecureReason;
import org.telegram.ui.Components.UniversalFragment;

public abstract class Shown extends UniversalFragment {

    private static Window open;

    private boolean whole;

    public static boolean allows(Window window) {
        return window != null && window == open;
    }

    private void allow(boolean allowed) {
        final Window window = allowed && !AndroidUtilities.isTablet() && !Duress.isActive() && getParentActivity() != null ? getParentActivity().getWindow() : null;
        if (open == window) {
            return;
        }
        final Window before = open;
        open = window;
        FlagSecureReason.refresh(before);
        FlagSecureReason.refresh(window);
    }

    @Override
    public void onBecomeFullyVisible() {
        super.onBecomeFullyVisible();
        allow(whole = true);
    }

    @Override
    public void onResume() {
        super.onResume();
        allow(whole);
    }

    @Override
    public void onPause() {
        allow(false);
        super.onPause();
    }

    @Override
    public void onTransitionAnimationStart(boolean isOpen, boolean backward) {
        allow(whole = false);
        super.onTransitionAnimationStart(isOpen, backward);
    }

    @Override
    public void prepareFragmentToSlide(boolean topFragment, boolean beginSlide) {
        super.prepareFragmentToSlide(topFragment, beginSlide);
        allow(whole = topFragment && !beginSlide);
    }

    @Override
    public void onFragmentDestroy() {
        allow(whole = false);
        super.onFragmentDestroy();
    }
}
