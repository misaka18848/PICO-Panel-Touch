package com.misaka.imetest;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

public class MainActivity extends Activity {
    static final String TAG = "PTImeTest";
    EditText edit;
    TextView status;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        LinearLayout ll = new LinearLayout(this);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setPadding(60, 50, 60, 50);
        ll.setBackgroundColor(0xFF101820);
        TextView title = new TextView(this);
        title.setText("IME Typing Test");
        title.setTextColor(0xFF4DD0E1);
        title.setTextSize(30);
        ll.addView(title);
        status = new TextView(this);
        status.setText("type here:");
        status.setTextColor(0xFFFFFFFF);
        status.setTextSize(22);
        ll.addView(status);
        edit = new EditText(this);
        edit.setTextSize(32);
        edit.setSingleLine(true);
        edit.setHint("touch here and type...");
        edit.setTextColor(0xFFFFFFFF);
        edit.setHintTextColor(0xFF888888);
        ll.addView(edit, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 110));
        edit.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s,int a,int b,int c){}
            public void onTextChanged(CharSequence s,int a,int b,int c){
                Log.i(TAG, "TEXT='" + s + "' len=" + s.length());
                status.setText("text=[" + s + "] len=" + s.length());
            }
            public void afterTextChanged(Editable s){}
        });
        Button btn = new Button(this);
        btn.setText("SHOW IME");
        btn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                edit.requestFocus();
                InputMethodManager imm = (InputMethodManager)
                        getSystemService(Context.INPUT_METHOD_SERVICE);
                imm.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT);
                Log.i(TAG, "showSoftInput requested");
            }
        });
        ll.addView(btn, new LinearLayout.LayoutParams(360, 110));
        setContentView(ll);
        Log.i(TAG, "created display=" + getDisplay().getDisplayId());
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() {
                edit.requestFocus();
                InputMethodManager imm = (InputMethodManager)
                        getSystemService(Context.INPUT_METHOD_SERVICE);
                boolean r = imm.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT);
                Log.i(TAG, "auto showSoftInput r=" + r + " display=" + getDisplay().getDisplayId());
            }
        }, 1500);
    }

    @Override protected void onResume(){ super.onResume(); Log.i(TAG,"onResume"); }
    @Override protected void onPause(){ super.onPause(); Log.i(TAG,"onPause"); }
}