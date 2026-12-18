package io.github.youzixstar.tietie;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.nfc.tech.IsoDep;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import io.github.youzixstar.tietie.protocol.Initiator;
import io.github.youzixstar.tietie.protocol.Protocol;
import io.github.youzixstar.tietie.protocol.ProtocolException;

/**
 * TieTie's single screen.
 *
 * <p>Both phones open this screen. One taps "去贴" and enters NFC reader mode;
 * the other stays passive and answers through {@link NfcCardService} (HCE).
 * One tap exchanges each phone's outbox text in both directions. The reader
 * runs {@link Initiator} on a worker thread while the card side is handled by
 * the HCE service; the UI refreshes whenever the shared history changes.
 */
public class MainActivity extends Activity {

    private static final int COLOR_BG = 0xFF0B0B0C;
    private static final int COLOR_SURFACE = 0xFF17171B;
    private static final int COLOR_LINE = 0xFF2B2B33;
    private static final int COLOR_ACCENT = 0xFFD7FF3F;
    private static final int COLOR_TEXT = 0xFFF2F2F2;
    private static final int COLOR_MUTED = 0xFF8D8D98;
    private static final int COLOR_DANGER = 0xFFFF7A6B;

    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    private Store store;
    private NfcAdapter nfcAdapter;
    private SharedPreferences prefs;
    private SharedPreferences.OnSharedPreferenceChangeListener prefsListener;

    private EditText outboxEdit;
    private TextView counterView;
    private Button tapButton;
    private TextView statusView;
    private LinearLayout latestContainer;
    private LinearLayout historyContainer;
    private TextView historyLabel;
    private TextView clearButton;

    /** Guards {@link #readerActive} and {@link #exchanging} across UI and NFC threads. */
    private final Object readerLock = new Object();
    private volatile boolean readerActive;
    private volatile boolean exchanging;
    private boolean bindingOutbox;

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        store = Store.get(this);
        nfcAdapter = NfcAdapter.getDefaultAdapter(this);
        prefs = getSharedPreferences(Store.PREFS_NAME, MODE_PRIVATE);

        configureWindow();
        setContentView(buildContent());
        bindOutbox();
        refreshReceived();
        updateTapButton();

        prefsListener = (sharedPreferences, key) -> {
            if (Store.KEY_HISTORY.equals(key)) {
                refreshReceived();
            }
        };
    }

    @Override
    protected void onResume() {
        super.onResume();
        prefs.registerOnSharedPreferenceChangeListener(prefsListener);
        refreshReceived();

        boolean isExchanging;
        synchronized (readerLock) {
            isExchanging = exchanging;
        }
        if (isExchanging) {
            setStatus("碰到了 · 正在交换…", COLOR_ACCENT);
        } else if (nfcAdapter == null) {
            setStatus("这台手机没有 NFC，贴不了", COLOR_DANGER);
        } else if (!nfcAdapter.isEnabled()) {
            setStatus("NFC 未开启 · 点「去贴」去系统设置打开", COLOR_ACCENT);
        } else {
            setStatus("准备就绪 · 等对方来贴", COLOR_MUTED);
        }
        updateTapButton();
    }

    @Override
    protected void onPause() {
        super.onPause();
        prefs.unregisterOnSharedPreferenceChangeListener(prefsListener);
        synchronized (readerLock) {
            readerActive = false;
        }
        disableReaderMode();
        keepScreenOn(false);
        updateTapButton();
    }

    @Override
    protected void onDestroy() {
        disableReaderMode();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ window / UI

    private void configureWindow() {
        Window window = getWindow();
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        window.setBackgroundDrawable(new ColorDrawable(COLOR_BG));
        window.setStatusBarColor(COLOR_BG);
        window.setNavigationBarColor(COLOR_BG);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.setStatusBarContrastEnforced(false);
            window.setNavigationBarContrastEnforced(false);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Draw behind the system bars and pad the root ourselves (edge-to-edge).
            window.setDecorFitsSystemWindows(false);
        }
    }

    private View buildContent() {
        ScrollView root = new ScrollView(this);
        root.setBackgroundColor(COLOR_BG);
        root.setFillViewport(true);
        root.setVerticalScrollBarEnabled(false);
        root.setOverScrollMode(View.OVER_SCROLL_NEVER);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(22), dp(20), dp(30));
        content.setFocusableInTouchMode(true);
        content.setBackgroundColor(COLOR_BG);
        root.addView(content, new ScrollView.LayoutParams(MATCH, WRAP));

        // Header: mark + title + version badge.
        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        MarkView mark = new MarkView(this);
        mark.setContentDescription("贴贴");
        headerRow.addView(mark, new LinearLayout.LayoutParams(dp(36), dp(42)));

        TextView title = text("贴贴", 42f, COLOR_TEXT, Typeface.BOLD);
        title.setLetterSpacing(-0.02f);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, WRAP, 1f);
        titleLp.leftMargin = dp(10);
        headerRow.addView(title, titleLp);

        TextView version = text("v0.1", 11f, COLOR_ACCENT, Typeface.NORMAL);
        version.setTypeface(Typeface.MONOSPACE);
        version.setLetterSpacing(0.08f);
        version.setBackground(roundRect(COLOR_SURFACE, 12, COLOR_LINE, 1));
        version.setPadding(dp(9), dp(5), dp(9), dp(5));
        headerRow.addView(version);
        content.addView(headerRow, new LinearLayout.LayoutParams(MATCH, WRAP));

        TextView subtitle = text("NFC DATA TRANSFER · 无网络 · 无蓝牙 · 只靠碰一下", 11f, COLOR_MUTED, Typeface.NORMAL);
        subtitle.setLetterSpacing(0.04f);
        subtitle.setPadding(0, dp(8), 0, 0);
        content.addView(subtitle, new LinearLayout.LayoutParams(MATCH, WRAP));

        addGap(content, 22);

        // Outbox card.
        LinearLayout outboxCard = new LinearLayout(this);
        outboxCard.setOrientation(LinearLayout.VERTICAL);
        outboxCard.setBackground(roundRect(COLOR_SURFACE, 22, 0, 0));
        outboxCard.setPadding(dp(16), dp(14), dp(16), dp(10));

        LinearLayout outboxHeader = new LinearLayout(this);
        outboxHeader.setOrientation(LinearLayout.HORIZONTAL);
        outboxHeader.setGravity(Gravity.CENTER_VERTICAL);
        TextView outboxLabel = text("我要传出的文字", 12f, COLOR_MUTED, Typeface.NORMAL);
        outboxLabel.setLetterSpacing(0.06f);
        outboxHeader.addView(outboxLabel, new LinearLayout.LayoutParams(0, WRAP, 1f));
        counterView = text("0 / 16 KiB", 11f, COLOR_MUTED, Typeface.NORMAL);
        counterView.setTypeface(Typeface.MONOSPACE);
        outboxHeader.addView(counterView);
        outboxCard.addView(outboxHeader, new LinearLayout.LayoutParams(MATCH, WRAP));

        outboxEdit = new EditText(this);
        outboxEdit.setBackground(null);
        outboxEdit.setTextColor(COLOR_TEXT);
        outboxEdit.setHintTextColor(COLOR_MUTED);
        outboxEdit.setHint("写点什么，贴一下传过去…");
        outboxEdit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        outboxEdit.setTypeface(Typeface.MONOSPACE);
        outboxEdit.setGravity(Gravity.TOP | Gravity.START);
        outboxEdit.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        outboxEdit.setSingleLine(false);
        outboxEdit.setMinLines(3);
        outboxEdit.setMaxLines(8);
        outboxEdit.setHorizontallyScrolling(false);
        outboxEdit.setHighlightColor(0x66D7FF3F);
        outboxEdit.setPadding(0, dp(10), 0, dp(6));
        outboxEdit.setFilters(new InputFilter[]{new Utf8InputFilter(Store.MAX_TEXT_BYTES)});
        outboxCard.addView(outboxEdit, new LinearLayout.LayoutParams(MATCH, WRAP));
        content.addView(outboxCard, new LinearLayout.LayoutParams(MATCH, WRAP));

        addGap(content, 14);

        // Primary action.
        tapButton = new Button(this);
        tapButton.setAllCaps(false);
        tapButton.setGravity(Gravity.CENTER);
        tapButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f);
        tapButton.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tapButton.setLetterSpacing(0.06f);
        tapButton.setStateListAnimator(null);
        tapButton.setMinWidth(0);
        tapButton.setMinimumWidth(0);
        tapButton.setMinHeight(0);
        tapButton.setMinimumHeight(0);
        tapButton.setPadding(0, 0, 0, 0);
        tapButton.setOnClickListener(v -> onTapPressed());
        content.addView(tapButton, new LinearLayout.LayoutParams(MATCH, dp(60)));

        addGap(content, 11);
        TextView hint = text("两台都打开贴贴 → 一台点「去贴」→ 手机背靠背贴紧", 12f, COLOR_MUTED, Typeface.NORMAL);
        hint.setGravity(Gravity.CENTER);
        hint.setLineSpacing(dp(3), 1f);
        content.addView(hint, new LinearLayout.LayoutParams(MATCH, WRAP));

        addGap(content, 12);
        statusView = text("", 13f, COLOR_MUTED, Typeface.NORMAL);
        statusView.setBackground(roundRect(COLOR_SURFACE, 16, 0, 0));
        statusView.setPadding(dp(14), dp(10), dp(14), dp(10));
        statusView.setLineSpacing(dp(3), 1f);
        content.addView(statusView, new LinearLayout.LayoutParams(MATCH, WRAP));

        addGap(content, 26);

        // Received section header.
        LinearLayout receivedHeader = new LinearLayout(this);
        receivedHeader.setOrientation(LinearLayout.HORIZONTAL);
        receivedHeader.setGravity(Gravity.CENTER_VERTICAL);
        TextView receivedLabel = text("最近收到", 13f, COLOR_TEXT, Typeface.BOLD);
        receivedLabel.setLetterSpacing(0.06f);
        receivedHeader.addView(receivedLabel, new LinearLayout.LayoutParams(0, WRAP, 1f));
        clearButton = text("清空记录", 12f, COLOR_MUTED, Typeface.NORMAL);
        clearButton.setBackground(roundRect(COLOR_SURFACE, 14, 0, 0));
        clearButton.setPadding(dp(11), dp(6), dp(11), dp(6));
        clearButton.setOnClickListener(v -> confirmClearHistory());
        receivedHeader.addView(clearButton);
        content.addView(receivedHeader, new LinearLayout.LayoutParams(MATCH, WRAP));

        addGap(content, 10);
        latestContainer = new LinearLayout(this);
        latestContainer.setOrientation(LinearLayout.VERTICAL);
        content.addView(latestContainer, new LinearLayout.LayoutParams(MATCH, WRAP));

        historyLabel = text("更早的", 11f, COLOR_MUTED, Typeface.NORMAL);
        historyLabel.setLetterSpacing(0.08f);
        historyLabel.setPadding(0, dp(16), 0, 0);
        historyLabel.setVisibility(View.GONE);
        content.addView(historyLabel, new LinearLayout.LayoutParams(MATCH, WRAP));

        historyContainer = new LinearLayout(this);
        historyContainer.setOrientation(LinearLayout.VERTICAL);
        content.addView(historyContainer, new LinearLayout.LayoutParams(MATCH, WRAP));

        addGap(content, 30);
        View divider = new View(this);
        divider.setBackgroundColor(COLOR_LINE);
        content.addView(divider, new LinearLayout.LayoutParams(MATCH, Math.max(1, dp(1))));
        addGap(content, 12);
        TextView footer = text("v0.1 · 只做数据链路 · 明文传输，别传密码或密钥", 11f, COLOR_MUTED, Typeface.NORMAL);
        footer.setLineSpacing(dp(3), 1f);
        content.addView(footer, new LinearLayout.LayoutParams(MATCH, WRAP));

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            EdgeToEdge.apply(root);
        }
        return root;
    }

    private void setStatus(String message, int color) {
        if (statusView == null) {
            return;
        }
        statusView.setText("●  " + message);
        statusView.setTextColor(color);
    }

    private void updateCounter() {
        if (counterView == null || outboxEdit == null) {
            return;
        }
        int bytes = outboxEdit.getText().toString().getBytes(StandardCharsets.UTF_8).length;
        counterView.setText(bytes + " / 16 KiB");
        counterView.setTextColor(bytes >= Store.MAX_TEXT_BYTES - 512 ? COLOR_ACCENT : COLOR_MUTED);
    }

    // ------------------------------------------------------------------ outbox

    private void bindOutbox() {
        bindingOutbox = true;
        outboxEdit.setText(store.getOutbox());
        outboxEdit.setSelection(outboxEdit.getText().length());
        bindingOutbox = false;
        updateCounter();

        outboxEdit.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                updateCounter();
                if (!bindingOutbox) {
                    store.setOutbox(s == null ? "" : s.toString());
                }
            }
        });
    }

    // ------------------------------------------------------------------ tap / reader mode

    private void onTapPressed() {
        boolean scanning;
        boolean busy;
        synchronized (readerLock) {
            scanning = readerActive;
            busy = exchanging;
        }
        if (busy) {
            return;
        }
        if (scanning) {
            cancelReading();
        } else {
            startReading();
        }
    }

    private void startReading() {
        if (nfcAdapter == null) {
            setStatus("这台手机没有 NFC，贴不了", COLOR_DANGER);
            return;
        }
        if (!nfcAdapter.isEnabled()) {
            setStatus("NFC 未开启 · 去系统设置把它打开", COLOR_ACCENT);
            openNfcSettings();
            return;
        }
        synchronized (readerLock) {
            if (readerActive || exchanging) {
                return;
            }
            readerActive = true;
        }
        updateTapButton();
        setStatus("去贴中…把手机贴到对方背面", COLOR_ACCENT);
        keepScreenOn(true);
        hideKeyboard();
        try {
            nfcAdapter.enableReaderMode(this, this::onTagDiscovered,
                    NfcAdapter.FLAG_READER_NFC_A
                            | NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK
                            | NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS,
                    null);
        } catch (RuntimeException e) {
            synchronized (readerLock) {
                readerActive = false;
            }
            keepScreenOn(false);
            updateTapButton();
            setStatus("无法进入读卡模式 · 再试一次", COLOR_DANGER);
        }
    }

    private void cancelReading() {
        synchronized (readerLock) {
            if (exchanging) {
                return;
            }
            readerActive = false;
        }
        disableReaderMode();
        keepScreenOn(false);
        updateTapButton();
        setStatus("已取消 · 再点「去贴」重来", COLOR_MUTED);
    }

    /**
     * Called on the NFC callback thread when a tag is discovered. Any blocking
     * ISO-DEP I/O is moved to a worker thread.
     */
    private void onTagDiscovered(Tag tag) {
        synchronized (readerLock) {
            if (!readerActive || exchanging) {
                return;
            }
            exchanging = true;
        }
        runOnUiThread(() -> {
            updateTapButton();
            setStatus("碰到了 · 正在交换…", COLOR_ACCENT);
        });

        final byte[] outgoing = store.getOutboxBytes();
        new Thread(() -> {
            IsoDep isoDep = null;
            byte[] received = null;
            String error = null;
            try {
                isoDep = IsoDep.get(tag);
                if (isoDep == null) {
                    throw new IOException("tag has no IsoDep technology");
                }
                isoDep.connect();
                isoDep.setTimeout(5000);
                received = new Initiator(isoDep::transceive).exchange(outgoing);
            } catch (ProtocolException e) {
                error = protocolErrorMessage(e);
            } catch (IOException e) {
                error = "贴得不够紧或中途断开了 · 移开重贴一次";
            } catch (RuntimeException e) {
                error = "读卡出错 · 移开重贴一次";
            } finally {
                if (isoDep != null) {
                    try {
                        isoDep.close();
                    } catch (IOException ignored) {
                        // The tag is already gone; nothing useful to do.
                    }
                }
            }

            if (received != null) {
                store.addReceived(new String(received, StandardCharsets.UTF_8));
            }
            final byte[] finalReceived = received;
            final String finalError = error;
            runOnUiThread(() -> finishReading(finalError, finalReceived));
        }, "tietie-nfc-exchange").start();
    }

    /** UI-thread completion of one exchange attempt. */
    private void finishReading(String error, byte[] received) {
        synchronized (readerLock) {
            readerActive = false;
            exchanging = false;
        }
        disableReaderMode();
        keepScreenOn(false);
        if (received != null) {
            setStatus("交换成功 · 收到 " + received.length + " 字节", COLOR_ACCENT);
            refreshReceived();
        } else {
            setStatus(error == null ? "交换失败 · 再试一次" : error, COLOR_DANGER);
        }
        updateTapButton();
    }

    private void updateTapButton() {
        if (tapButton == null) {
            return;
        }
        boolean scanning;
        boolean busy;
        synchronized (readerLock) {
            scanning = readerActive;
            busy = exchanging;
        }
        if (busy) {
            tapButton.setText("交换中…");
            tapButton.setEnabled(false);
            tapButton.setAlpha(0.7f);
            stylePrimaryButton();
        } else if (scanning) {
            tapButton.setText("取消");
            tapButton.setEnabled(true);
            tapButton.setAlpha(1f);
            styleOutlineButton();
        } else {
            tapButton.setText("去贴");
            boolean available = nfcAdapter != null;
            tapButton.setEnabled(available);
            tapButton.setAlpha(available ? 1f : 0.35f);
            stylePrimaryButton();
        }
    }

    private void stylePrimaryButton() {
        GradientDrawable bg = roundRect(COLOR_ACCENT, 28, 0, 0);
        tapButton.setBackground(new RippleDrawable(
                ColorStateList.valueOf(0x40FFFFFF), bg, null));
        tapButton.setTextColor(COLOR_BG);
    }

    private void styleOutlineButton() {
        GradientDrawable bg = roundRect(COLOR_SURFACE, 28, COLOR_ACCENT, 1);
        tapButton.setBackground(new RippleDrawable(
                ColorStateList.valueOf(0x40D7FF3F), bg, null));
        tapButton.setTextColor(COLOR_ACCENT);
    }

    private String protocolErrorMessage(ProtocolException e) {
        int sw = e.getSw();
        if (sw == Protocol.SW_UNSUPPORTED || sw == Protocol.SW_GENERIC) {
            return "没对上 · 对方不是贴贴，或另一台没打开贴贴";
        }
        if (sw == Protocol.SW_TOO_LARGE) {
            return "内容太大 · 超出对方能接收的上限";
        }
        if (sw == Protocol.SW_BAD_CRC
                || sw == Protocol.SW_BAD_LENGTH
                || sw == Protocol.SW_BAD_SEQUENCE
                || sw == Protocol.SW_BAD_STATE) {
            return "交换被打断 · 贴紧一点再试一次";
        }
        return "交换失败（SW=" + String.format(Locale.US, "%04X", sw) + "）· 再试一次";
    }

    private void disableReaderMode() {
        NfcAdapter adapter = nfcAdapter;
        if (adapter == null) {
            return;
        }
        try {
            adapter.disableReaderMode(this);
        } catch (RuntimeException ignored) {
            // Reader mode was not enabled or the adapter went away; safe to ignore.
        }
    }

    private void keepScreenOn(boolean on) {
        if (on) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null && outboxEdit != null) {
            imm.hideSoftInputFromWindow(outboxEdit.getWindowToken(), 0);
        }
    }

    private void openNfcSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_NFC_SETTINGS));
        } catch (ActivityNotFoundException e) {
            try {
                startActivity(new Intent(Settings.ACTION_WIRELESS_SETTINGS));
            } catch (ActivityNotFoundException e2) {
                Toast.makeText(this, "请到系统设置里打开 NFC", Toast.LENGTH_SHORT).show();
            }
        }
    }

    // ------------------------------------------------------------------ received list

    private void refreshReceived() {
        if (store == null || latestContainer == null || historyContainer == null
                || clearButton == null || historyLabel == null) {
            return;
        }
        List<Store.Entry> entries = store.getHistory();

        latestContainer.removeAllViews();
        historyContainer.removeAllViews();
        clearButton.setVisibility(entries.isEmpty() ? View.GONE : View.VISIBLE);
        historyLabel.setVisibility(entries.size() > 1 ? View.VISIBLE : View.GONE);

        if (entries.isEmpty()) {
            TextView empty = text("还没有收到内容。\n两台手机都打开贴贴，一台点「去贴」，贴一下试试。",
                    13f, COLOR_MUTED, Typeface.NORMAL);
            empty.setGravity(Gravity.CENTER);
            empty.setLineSpacing(dp(5), 1f);
            empty.setPadding(dp(18), dp(26), dp(18), dp(26));
            empty.setBackground(roundRect(COLOR_SURFACE, 22, 0, 0));
            latestContainer.addView(empty, new LinearLayout.LayoutParams(MATCH, WRAP));
            return;
        }

        latestContainer.addView(buildLatestCard(entries.get(0)), new LinearLayout.LayoutParams(MATCH, WRAP));
        for (int i = 1; i < entries.size(); i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, WRAP);
            lp.topMargin = dp(8);
            historyContainer.addView(buildHistoryRow(entries.get(i)), lp);
        }
    }

    private View buildLatestCard(Store.Entry entry) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundRect(COLOR_SURFACE, 22, 0, 0));
        card.setPadding(dp(16), dp(14), dp(16), dp(16));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView time = text(formatTime(entry.time), 11f, COLOR_ACCENT, Typeface.BOLD);
        time.setTypeface(Typeface.MONOSPACE);
        time.setLetterSpacing(0.06f);
        header.addView(time, new LinearLayout.LayoutParams(0, WRAP, 1f));
        int bytes = entry.text.getBytes(StandardCharsets.UTF_8).length;
        TextView size = text(entry.text.isEmpty() ? "空内容" : "收到 " + bytes + " 字节", 11f, COLOR_MUTED, Typeface.NORMAL);
        header.addView(size);
        card.addView(header, new LinearLayout.LayoutParams(MATCH, WRAP));

        TextView body = new TextView(this);
        body.setText(entry.text.isEmpty() ? "（对方没有写内容，只完成了一次贴贴）" : entry.text);
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        body.setTextColor(entry.text.isEmpty() ? COLOR_MUTED : COLOR_TEXT);
        body.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        body.setLineSpacing(dp(5), 1f);
        body.setTextIsSelectable(true);
        body.setPadding(0, dp(11), 0, 0);
        card.addView(body, new LinearLayout.LayoutParams(MATCH, WRAP));
        return card;
    }

    private View buildHistoryRow(Store.Entry entry) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setBackground(roundRect(COLOR_SURFACE, 18, 0, 0));
        row.setPadding(dp(14), dp(11), dp(14), dp(12));

        TextView time = text(formatTime(entry.time), 10f, COLOR_MUTED, Typeface.NORMAL);
        time.setTypeface(Typeface.MONOSPACE);
        row.addView(time);

        TextView body = text(entry.text.isEmpty() ? "（空内容）" : entry.text,
                14f, entry.text.isEmpty() ? COLOR_MUTED : COLOR_TEXT, Typeface.NORMAL);
        body.setMaxLines(3);
        body.setEllipsize(TextUtils.TruncateAt.END);
        body.setLineSpacing(dp(3), 1f);
        body.setPadding(0, dp(5), 0, 0);
        row.addView(body);
        return row;
    }

    private void confirmClearHistory() {
        new AlertDialog.Builder(this)
                .setTitle("清空记录？")
                .setMessage("会删掉这台手机上收到的全部文字，不会影响对方手机。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清空", (dialog, which) -> {
                    store.clearHistory();
                    refreshReceived();
                    setStatus("记录已清空", COLOR_MUTED);
                })
                .show();
    }

    private String formatTime(long millis) {
        if (millis <= 0L) {
            return "--";
        }
        return new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(new Date(millis));
    }

    // ------------------------------------------------------------------ view helpers

    private TextView text(String value, float sizeSp, int color, int style) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        view.setTextColor(color);
        view.setTypeface(Typeface.create("sans-serif", style));
        return view;
    }

    private void addGap(LinearLayout parent, int heightDp) {
        View spacer = new View(this);
        parent.addView(spacer, new LinearLayout.LayoutParams(MATCH, dp(heightDp)));
    }

    private GradientDrawable roundRect(int fillColor, int radiusDp, int strokeColor, int strokeDp) {
        GradientDrawable shape = new GradientDrawable();
        shape.setShape(GradientDrawable.RECTANGLE);
        shape.setColor(fillColor);
        shape.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) {
            shape.setStroke(dp(strokeDp), strokeColor);
        }
        return shape;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    /** Two vertical acid-lime pills: a tiny in-app echo of the launcher icon. */
    private final class MarkView extends View {

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        MarkView(Context context) {
            super(context);
            paint.setColor(COLOR_ACCENT);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float width = getWidth();
            float height = getHeight();
            float barWidth = width * 0.28f;
            float gap = width * 0.12f;
            float left = (width - (barWidth * 2f + gap)) / 2f;
            float top = height * 0.12f;
            float bottom = height * 0.88f;
            float radius = barWidth / 2f;
            canvas.drawRoundRect(left, top, left + barWidth, bottom, radius, radius, paint);
            float rightLeft = left + barWidth + gap;
            canvas.drawRoundRect(rightLeft, top, rightLeft + barWidth, bottom, radius, radius, paint);
        }
    }

    /**
     * Limits the outbox to a number of UTF-8 bytes. Insertions that would go
     * over the limit are cut at a code-point boundary; the rest is rejected.
     */
    private static final class Utf8InputFilter implements InputFilter {

        private final int maxBytes;

        Utf8InputFilter(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public CharSequence filter(CharSequence source, int start, int end,
                                   Spanned dest, int dstart, int dend) {
            if (source == null) {
                return null;
            }
            int fixedBytes = utf8Length(dest.subSequence(0, dstart))
                    + utf8Length(dest.subSequence(dend, dest.length()));
            int allowed = maxBytes - fixedBytes;
            if (allowed <= 0) {
                return end > start ? "" : null;
            }
            int used = 0;
            int index = start;
            while (index < end) {
                int codePoint = Character.codePointAt(source, index);
                int size = utf8Bytes(codePoint);
                if (used + size > allowed) {
                    break;
                }
                used += size;
                index += Character.charCount(codePoint);
            }
            if (index >= end) {
                return null;
            }
            return source.subSequence(start, index);
        }

        private static int utf8Length(CharSequence value) {
            int bytes = 0;
            for (int i = 0; i < value.length(); ) {
                int codePoint = Character.codePointAt(value, i);
                bytes += utf8Bytes(codePoint);
                i += Character.charCount(codePoint);
            }
            return bytes;
        }

        private static int utf8Bytes(int codePoint) {
            if (codePoint <= 0x7F) {
                return 1;
            }
            if (codePoint <= 0x7FF) {
                return 2;
            }
            if (codePoint <= 0xFFFF) {
                return 3;
            }
            return 4;
        }
    }

    /**
     * API 30+ inset handling kept in its own class so older devices never
     * resolve {@code WindowInsets.Type} at class-load time.
     */
    private static final class EdgeToEdge {

        static void apply(View root) {
            root.setOnApplyWindowInsetsListener((view, windowInsets) -> {
                Insets bars = windowInsets.getInsets(
                        WindowInsets.Type.systemBars()
                                | WindowInsets.Type.displayCutout()
                                | WindowInsets.Type.ime());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return windowInsets;
            });
        }
    }
}
