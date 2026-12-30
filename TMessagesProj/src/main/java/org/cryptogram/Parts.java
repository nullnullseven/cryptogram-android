package org.cryptogram;

import android.app.Activity;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Intent;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.core.app.CoreComponentFactory;

import org.telegram.messenger.AppStartReceiver;
import org.telegram.messenger.NotificationsService;

@RequiresApi(28)
public class Parts extends CoreComponentFactory {

    @NonNull
    @Override
    public Activity instantiateActivity(@NonNull ClassLoader loader, @NonNull String name, Intent intent) throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        return Gate.isClosed() ? new Entry() : super.instantiateActivity(loader, name, intent);
    }

    @NonNull
    @Override
    public BroadcastReceiver instantiateReceiver(@NonNull ClassLoader loader, @NonNull String name, Intent intent) throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        return Gate.isClosed() ? new Gate.QuietReceiver(name.equals(AppStartReceiver.class.getName())) : super.instantiateReceiver(loader, name, intent);
    }

    @NonNull
    @Override
    public Service instantiateService(@NonNull ClassLoader loader, @NonNull String name, Intent intent) throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        return Gate.isClosed() ? new Gate.QuietService(name.equals(NotificationsService.class.getName())) : super.instantiateService(loader, name, intent);
    }
}
