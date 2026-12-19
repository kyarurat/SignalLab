package top.kyarurat.signallab;
import android.content.*;
public final class OnBoot extends BroadcastReceiver {
    public void onReceive(Context context, Intent intent) {
        PanelProvider.share(context, PanelProvider.selected(context));
    }
}
