package com.kidguard.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;

import androidx.core.content.ContextCompat;

import com.getcapacitor.BridgeActivity;
import com.kidguard.app.plugin.NativeScreenCapturePlugin;
import com.kidguard.app.receiver.BootCompletedReceiver;
import com.kidguard.app.service.CrashReporter;

public class MainActivity extends BridgeActivity {
  private BroadcastReceiver userPresentReceiver;

  @Override
  protected void onCreate(Bundle savedInstanceState) {
    CrashReporter.install(this);
    registerPlugin(NativeScreenCapturePlugin.class);
    super.onCreate(savedInstanceState);

    userPresentReceiver = new BroadcastReceiver() {
      @Override
      public void onReceive(Context context, Intent intent) {
        if (intent != null) {
          BootCompletedReceiver.startHeartbeatService(context, intent.getAction());
        }
      }
    };
    ContextCompat.registerReceiver(
        this,
        userPresentReceiver,
        new IntentFilter(Intent.ACTION_USER_PRESENT),
        ContextCompat.RECEIVER_NOT_EXPORTED
    );
  }

  @Override
  public void onDestroy() {
    if (userPresentReceiver != null) {
      unregisterReceiver(userPresentReceiver);
      userPresentReceiver = null;
    }
    super.onDestroy();
  }
}
