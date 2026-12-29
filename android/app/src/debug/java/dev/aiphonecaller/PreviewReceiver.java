package dev.aiphonecaller;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.SystemClock;
import android.util.Log;
import android.view.ContextThemeWrapper;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import dev.aiphonecaller.core.AiConversation;
import dev.aiphonecaller.core.AssistantDesk;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;

/**
 * Draws the screens with invented content into pictures, without showing anything on the phone, and
 * tries out the encrypted storage. The real app does not allow screenshots. Exists in the debug build
 * only, which can neither take a key nor place a real call.
 */
public final class PreviewReceiver extends BroadcastReceiver {
    private static final HomeScreen.Actions NOTHING = new HomeScreen.Actions() {
        @Override public void openSettings() {}
        @Override public void openShizuku() {}
        @Override public void openSetup() {}
        @Override public void reconnect() {}
        @Override public void pickContact() {}
        @Override public void editPerson(People.Person person, String number) {}
        @Override public void openPeople() {}
        @Override public void openCalls() {}
        @Override public void openAnswering() {}
        @Override public void openAssistants() {}
        @Override public void callIn(OtherApp app, People.Person person, String task) {}
        @Override public void saveTask(String text) {}
        @Override public void deleteTask(Tasks.Task task) {}
        @Override public void call(String number, String task) {}
    };

    private static final People.Person SHOP = new People.Person("1", "巷口便當", List.of("0212345678", "0912345678"), List.of("LINE：巷口便當"), false,
            "取餐人姓王，電話末三碼678", "老闆很忙，講話要簡短");
    private static final String TASK = "訂三個雞腿便當，中午十二點自取，問總共多少錢。";
    private static final CallResult RESULT = new CallResult("已訂好三個雞腿便當，中午十二點自取，總共330元。", true, List.of(
            new CallResult.Point(CallResult.Kind.ANSWER, "總金額", "330元", "三個雞腿便當一共三百三十元", true),
            new CallResult.Point(CallResult.Kind.PROMISE, "取餐", "可以外送", "", false),
            new CallResult.Point(CallResult.Kind.OPEN, "付款方式", "對方沒有回答能不能刷卡", "", true)), 0.0002);
    private static final List<LiveCall.Entry> SAID = List.of(
            new LiveCall.Entry(LiveCall.Kind.AI, "a", "您好，我是AI語音助理，代替這支號碼的使用者來電，想訂三個雞腿便當。", false),
            new LiveCall.Entry(LiveCall.Kind.OTHER, "b", "好，什麼時候要拿？", false),
            new LiveCall.Entry(LiveCall.Kind.AI, "c", "中午十二點自取。請問總共多少錢？也想請問能不能", true),
            new LiveCall.Entry(LiveCall.Kind.OTHER, "d", "三個雞腿便當一共三百三十元。", false));

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent.hasExtra("link")) {
            tryLink(context);
            return;
        }
        if (intent.hasExtra("alone")) {
            tryAlone(context, intent.getStringExtra("alone").equals("begin"));
            return;
        }
        check(context);
        for (boolean dark : new boolean[] {false, true}) {
            Configuration look = new Configuration(context.getResources().getConfiguration());
            look.uiMode = look.uiMode & ~Configuration.UI_MODE_NIGHT_MASK | (dark ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO);
            Context themed = new ContextThemeWrapper(context.createConfigurationContext(look), R.style.App);
            String name = dark ? "-dark" : "-light";
            draw(themed, home(themed, true), "home" + name);
            draw(themed, home(themed, false), "notice" + name);
            drawLong(themed, home(themed, false), "home-all" + name);
            HomeScreen placing = new HomeScreen(themed, NOTHING);
            placing.show(HelperLink.State.READY, true, true);
            placing.show(List.of(SHOP), List.of(new Tasks.Task("訂便當", "x")), List.of());
            placing.setTask(TASK);
            placing.choose(OtherApp.LINE);
            draw(themed, placing.view, "place" + name);
            draw(themed, call(themed, LiveCall.Stage.TALKING), "call" + name);
            draw(themed, call(themed, LiveCall.Stage.ENDED), "ended" + name);
            draw(themed, person(themed), "person" + name);
            drawLong(themed, person(themed), "person-all" + name);
            View demand = page(themed, R.string.demand_title, R.string.save);
            demand.findViewById(R.id.bottom).setVisibility(View.GONE);
            DebuggingActivity.show(demand.findViewById(R.id.content), true, dark, dark, dark, null);
            drawLong(themed, demand, "demand" + name);
            View settings = LayoutInflater.from(themed).inflate(R.layout.settings, null);
            SettingsActivity.show(settings, AiService.OPENAI, java.util.EnumSet.of(AiService.OPENAI), false, false);
            draw(themed, settings, "settings" + name);
            SettingsActivity.show(settings, AiService.GOOGLE, java.util.EnumSet.allOf(AiService.class), false, true);
            draw(themed, settings, "settings-google" + name);
            View setup = LayoutInflater.from(themed).inflate(R.layout.page, null);
            setup.<TextView>findViewById(R.id.title).setText(R.string.setup_title);
            SetupActivity.show(setup.findViewById(R.id.content), new SetupActivity.Step[] {
                    new SetupActivity.Step(R.string.step_debugging, R.string.step_debugging_text, true, R.string.open_developer, () -> {}),
                    new SetupActivity.Step(R.string.step_wifi, R.string.step_wifi_text, false, R.string.open_developer, () -> {}),
                    new SetupActivity.Step(R.string.step_pair, R.string.step_pair_text, null, R.string.open_shizuku, () -> {}),
            });
            draw(themed, setup, "setup" + name);
            draw(themed, answering(themed), "answering" + name);
            draw(themed, assistants(themed, false), "assistants" + name);
            drawLong(themed, assistants(themed, true), "news" + name);
            View claude = page(themed, R.string.claude_task, R.string.save);
            ClaudeTaskActivity.form(claude.findViewById(R.id.content), null);
            draw(themed, claude, "claude" + name);
            draw(themed, connect(themed), "connect" + name);
            draw(themed, approve(themed, dark), "approve" + name);
            draw(themed, greeting(themed), "greeting" + name);
            draw(themed, past(themed), "past" + name);
        }
        Bitmap icon = Bitmap.createBitmap(384, 384, Bitmap.Config.ARGB_8888);
        Drawable launcher = context.getDrawable(R.mipmap.ic_launcher);
        launcher.setBounds(0, 0, 384, 384);
        launcher.draw(new Canvas(icon));
        save(context, icon, "icon");
        setResultData("done");
    }

    /** One line for every check, so that a failure can be told apart. */
    /**
     * Opens the tunnel as far as the login page of Tailscale and closes it again. Shows that the process of its own, the way
     * between the two and both libraries work on this phone. Nobody logs in.
     */
    /** What the app must not do with debugging. This build may switch nothing, and debugging is on, or it could not run here. */
    private static void debugging(Context context, List<String> lines) {
        try {
            AdbKey key = AdbKey.load();
            lines.add("wireless debugging only with TLS, nothing is signed otherwise " + (says(20, port -> AdbConnection.openSecured(port, key)) == 0));
            lines.add("only the kind of question that adbd asks is signed " + (says(35, port -> AdbConnection.open(port, key, 0)) == 0));
            lines.add("and that one is " + (says(20, port -> AdbConnection.open(port, key, 0)) == 256));
            lines.add("with TLS the key proves itself " + getsInSecured(key));
            Preferences.debugsOnDemand(context, true);
            lines.add("not ready without a key that is allowed " + (HelperLink.state(context) == HelperLink.State.KEY_UNKNOWN && !PortJob.isNeeded(context)));
            if (android.provider.Settings.Global.getInt(context.getContentResolver(), android.provider.Settings.Global.ADB_ENABLED, 0) != 0) {
                lines.add("what the user has switched on is not ours " + (!Debugging.on(context) && !Preferences.isDebuggingBorrowed(context) && Debugging.isLeftOn(context) && HelperLink.isLeftOn(context)));
            } else {
                boolean isRefused = false;
                try {
                    Debugging.on(context);
                } catch (IOException notAllowed) {
                    isRefused = true;
                }
                lines.add("without the permission it is refused " + isRefused);
            }
            Debugging.off(context);
            Debugging.wirelessOff(context);
            Preferences.debuggingBorrowed(context, SystemClock.elapsedRealtime(), 0);
            Debugging.off(context); // this build may not
            lines.add("it is not forgotten when it cannot be switched off " + (Preferences.isDebuggingBorrowed(context) && Debugging.isForgotten(context)));
            Preferences.debuggingGivenBack(context);
        } catch (IOException | java.security.GeneralSecurityException error) {
            lines.add("debugging false " + error);
        } finally {
            Preferences.debugsOnDemand(context, false);
        }
    }

    private interface Visit {
        AutoCloseable to(int port) throws Exception;
    }

    /** Somebody who pretends to be adbd and asks for a signature of so many bytes. Returns how long the answer is, or 0 when there is none. */
    private static int says(int token, Visit visit) throws IOException {
        try (java.net.ServerSocket server = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByAddress(new byte[] {127, 0, 0, 1}))) {
            Thread visitor = new Thread(() -> {
                try (AutoCloseable connection = visit.to(server.getLocalPort())) {
                    Log.i("Preview", "it went in");
                } catch (Exception refused) {
                    Log.i("Preview", "refused: " + refused.getClass().getSimpleName());
                }
            }, "visitor");
            visitor.start();
            server.setSoTimeout(3_000);
            try (java.net.Socket guest = server.accept()) {
                guest.setSoTimeout(3_000);
                java.io.DataInputStream input = new java.io.DataInputStream(guest.getInputStream());
                input.readFully(new byte[24 + 7]); // CNXN with "host::" and its end
                guest.getOutputStream().write(java.nio.ByteBuffer.allocate(24 + token).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        .putInt(0x48545541).putInt(1).putInt(0).putInt(token).putInt(0).putInt(~0x48545541).array());
                byte[] head = new byte[24];
                input.readFully(head);
                return java.nio.ByteBuffer.wrap(head).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(12);
            } catch (java.io.EOFException | java.net.SocketException hungUp) {
                return 0;
            }
        }
    }

    /** Pretends to be adbd with wireless debugging, which wants TLS and a certificate. Whether the app gets in, and with the key that the user has allowed. */
    private static boolean getsInSecured(AdbKey key) throws IOException, java.security.GeneralSecurityException {
        // A key of another kind for the server, so that only the one of the app is tried out.
        java.security.KeyPairGenerator maker = java.security.KeyPairGenerator.getInstance("EC", "AndroidKeyStore");
        maker.initialize(new android.security.keystore.KeyGenParameterSpec.Builder("server", android.security.keystore.KeyProperties.PURPOSE_SIGN)
                .setDigests(android.security.keystore.KeyProperties.DIGEST_NONE, android.security.keystore.KeyProperties.DIGEST_SHA256).build());
        java.security.PrivateKey secret = maker.generateKeyPair().getPrivate();
        java.security.KeyStore store = java.security.KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        java.security.cert.X509Certificate certificate = (java.security.cert.X509Certificate) store.getCertificate("server");
        javax.net.ssl.KeyManager identity = new javax.net.ssl.X509ExtendedKeyManager() {
            @Override
            public String chooseServerAlias(String type, java.security.Principal[] issuers, java.net.Socket socket) {
                return type.startsWith("EC") ? "server" : null;
            }

            @Override
            public java.security.cert.X509Certificate[] getCertificateChain(String alias) {
                return new java.security.cert.X509Certificate[] {certificate};
            }

            @Override
            public java.security.PrivateKey getPrivateKey(String alias) {
                return secret;
            }

            @Override
            public String chooseClientAlias(String[] types, java.security.Principal[] issuers, java.net.Socket socket) {
                return null;
            }

            @Override
            public String[] getClientAliases(String type, java.security.Principal[] issuers) {
                return null;
            }

            @Override
            public String[] getServerAliases(String type, java.security.Principal[] issuers) {
                return null;
            }
        };
        java.util.concurrent.atomic.AtomicReference<java.security.PublicKey> shown = new java.util.concurrent.atomic.AtomicReference<>();
        javax.net.ssl.SSLContext tls = javax.net.ssl.SSLContext.getInstance("TLSv1.3");
        tls.init(new javax.net.ssl.KeyManager[] {identity}, new javax.net.ssl.TrustManager[] {new javax.net.ssl.X509TrustManager() {
            @Override
            public void checkClientTrusted(java.security.cert.X509Certificate[] chain, String type) {
                shown.set(chain[0].getPublicKey());
            }

            @Override
            public void checkServerTrusted(java.security.cert.X509Certificate[] chain, String type) {}

            @Override
            public java.security.cert.X509Certificate[] getAcceptedIssuers() {
                return new java.security.cert.X509Certificate[0];
            }
        }}, null);
        java.util.concurrent.atomic.AtomicBoolean isIn = new java.util.concurrent.atomic.AtomicBoolean();
        try (java.net.ServerSocket server = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByAddress(new byte[] {127, 0, 0, 1}))) {
            Thread visitor = new Thread(() -> {
                try (AdbConnection connection = AdbConnection.openSecured(server.getLocalPort(), key)) {
                    isIn.set(true);
                } catch (IOException | java.security.GeneralSecurityException refused) {
                    Log.w("Preview", "refused", refused);
                }
            }, "visitor");
            visitor.start();
            server.setSoTimeout(3_000);
            try (java.net.Socket guest = server.accept()) {
                guest.setSoTimeout(3_000);
                java.io.DataInputStream input = new java.io.DataInputStream(guest.getInputStream());
                input.readFully(new byte[24 + 7]); // CNXN with "host::" and its end
                guest.getOutputStream().write(head(0x534c5453, 0x01000000));
                input.readFully(new byte[24]); // STLS
                javax.net.ssl.SSLSocket secured = (javax.net.ssl.SSLSocket) tls.getSocketFactory().createSocket(guest, "127.0.0.1", guest.getPort(), true);
                secured.setUseClientMode(false);
                secured.setNeedClientAuth(true);
                secured.startHandshake();
                secured.getOutputStream().write(head(0x4e584e43, 0x01000001));
                visitor.join(3_000);
            } catch (InterruptedException stopped) {
                return false;
            }
        }
        if (!isIn.get() || !(shown.get() instanceof java.security.interfaces.RSAPublicKey proven)) return false;
        String known = java.util.Base64.getEncoder().encodeToString(AdbKey.encode(proven.getModulus(), proven.getPublicExponent().intValueExact()));
        return new String(key.publicKey(), StandardCharsets.UTF_8).startsWith(known + " ");
    }

    /** A message of adbd without anything in it. */
    private static byte[] head(int command, int first) {
        return java.nio.ByteBuffer.allocate(24).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(command).putInt(first).putInt(0).putInt(0).putInt(0).putInt(~command).array();
    }

    private void tryLink(Context context) {
        PendingResult result = goAsync();
        new Thread(() -> {
            List<String> lines = new ArrayList<>();
            Assistants assistants = Assistants.get(context);
            assistants.turn(true);
            for (int i = 0; i < 40 && assistants.state().login().isEmpty(); ++i) SystemClock.sleep(500);
            lines.add("step " + assistants.state().step() + ", login page " + !assistants.state().login().isEmpty() + ", problem " + assistants.state().problem());
            lines.add("no address without a login " + assistants.address().isEmpty());
            lines.add("nobody gets an answer yet " + (assistants.handle("{\"ticket\":1}".getBytes(StandardCharsets.UTF_8)) == null));
            try {
                lines.add("Go is not in the main process " + Files.readAllLines(new File("/proc/self/maps").toPath()).stream().noneMatch(line -> line.contains("libtunnel")));
            } catch (IOException error) {
                lines.add("maps unreadable");
            }
            assistants.turn(false);
            lines.add("off again " + assistants.state().step().isEmpty());
            debugging(context, lines);
            try {
                Files.write(new File(context.getFilesDir(), "link.txt").toPath(), lines);
            } catch (IOException error) {
                Log.e("Preview", "not written", error);
            }
            result.finish();
        }, "link").start();
    }

    /** Two halves: preview.sh ends this process in between, and the link has to find the new one by itself. */
    private void tryAlone(Context context, boolean begins) {
        PendingResult result = goAsync();
        new Thread(() -> {
            Assistants assistants = Assistants.get(context);
            if (begins) assistants.turn(true);
            for (int i = 0; i < 60 && assistants.state().step().isEmpty(); ++i) SystemClock.sleep(500);
            String line = (begins ? "the link tells the app " : "it also tells the app that came after a crash ") + !assistants.state().step().isEmpty();
            if (!begins) assistants.turn(false);
            try {
                Files.write(new File(context.getFilesDir(), begins ? "begin.txt" : "alone.txt").toPath(), List.of(line));
            } catch (IOException error) {
                Log.e("Preview", "not written", error);
            }
            result.finish();
        }, "alone").start();
    }

    private static void check(Context context) {
        List<String> lines = new ArrayList<>();
        try {
            People people = new People(context);
            people.save(SHOP);
            people.save(new People.Person("2", "別人", List.of("0287654321"), List.of("LINE：小明"), true, "不能讓便當店知道的事", ""));
            lines.add("same number with country code: " + SHOP.name().equals(people.find("+886 2 1234 5678").name()));
            lines.add("mobile with country code: " + (people.find("+886912345678") != null));
            lines.add("unknown number: " + (people.find("0223456789") == null));
            people.save(new People.Person("1", "巷口便當2", SHOP.numbers(), List.of(), false, "", ""));
            lines.add("changed, not doubled: " + (people.all().size() == 2 && people.find("0212345678").name().equals("巷口便當2")));
            String prompt = Prompt.forCall(context, SHOP, null, TASK);
            lines.add("prompt has the notes: " + (prompt.contains(SHOP.mayKnow()) && prompt.contains(SHOP.wishes()) && prompt.endsWith(TASK) && !prompt.contains("{")));
            lines.add("prompt has nothing of others: " + !prompt.contains("不能讓便當店知道的事"));
            byte[] stored = Files.readAllBytes(new File(context.getNoBackupFilesDir(), "people").toPath());
            lines.add("encrypted: " + !new String(stored, StandardCharsets.UTF_8).contains("巷口"));
            lines.add("a name in an app counts when they call only if the user wants that: " + (people.findCalling(OtherApp.LINE, "小明") != null
                    && people.findCalling(OtherApp.MESSENGER, "小明") == null && people.findCalling(OtherApp.LINE, "小明 2") == null && people.findCalling(OtherApp.LINE, "") == null));
            people.save(SHOP);
            lines.add("without that nobody gets notes by a name: " + (people.find("LINE：巷口便當") != null && people.findCalling(OtherApp.LINE, "巷口便當") == null));
            people.save(new People.Person("3", "像號碼", List.of(), List.of("LINE：0212345678"), true, "x", ""));
            lines.add("the AI does not talk to somebody else than the one who was chosen: " + (CallService.isSomebodyElse(SHOP, OtherApp.LINE, "別人") && CallService.isSomebodyElse(SHOP, OtherApp.MESSENGER, "巷口便當")
                    && !CallService.isSomebodyElse(SHOP, OtherApp.LINE, "巷口便當") && !CallService.isSomebodyElse(SHOP, OtherApp.LINE, "") && !CallService.isSomebodyElse(null, OtherApp.LINE, "別人")));
            lines.add("a name is no number: " + (people.find("0212345678").id().equals("1") && people.findCalling(OtherApp.LINE, "0212345678").id().equals("3")
                    && people.findCalling(OtherApp.LINE, "0287654321") == null));
            // A pair that adb has made for this check; nothing was ever allowed with it.
            lines.add("the debugging key has the form of adb: " + java.util.Base64.getEncoder().encodeToString(AdbKey.encode(new java.math.BigInteger(ADB_MODULUS, 16), 65537)).equals(ADB_KEY));
            debuggingKey(lines);
            lines.add("nothing that cannot be seen makes another name: " + (people.findCalling(OtherApp.LINE, " 小\u200b明\u202e ") != null));
            people.delete("3");
            people.save(new People.Person("1", "巷口便當2", SHOP.numbers(), List.of(), false, "", ""));
            people.delete("2");
            lines.add("deleted: " + (people.find("0287654321") == null));

            Tasks tasks = new Tasks(context);
            tasks.save(new Tasks.Task("訂便當", TASK));
            tasks.save(new Tasks.Task("訂便當", "別的"));
            lines.add("task replaced: " + (tasks.all().size() == 1 && tasks.all().get(0).text().equals("別的")));

            PastCalls calls = new PastCalls(context);
            long now = System.currentTimeMillis();
            for (long time : new long[] {now, now - PastCalls.KEEP_MS + 60_000, now - PastCalls.KEEP_MS - 60_000}) {
                calls.save(new PastCalls.PastCall(time, true, "巷口便當", "0212345678", TASK, 54_000, 0.03, RESULT, SAID, false, false, null, AiService.OPENAI));
            }
            List<PastCalls.PastCall> kept = calls.all();
            lines.add("only 30 days kept: " + (kept.size() == 2 && kept.get(0).time() == now));
            lines.add("call unchanged: " + (kept.get(0).result().equals(RESULT) && kept.get(0).entries().get(2).interrupted()
                    && kept.get(0).entries().get(3).text().equals(SAID.get(3).text())));
            File cutOff = new File(context.getNoBackupFilesDir(), "call-" + (now - PastCalls.KEEP_MS - 120_000) + ".new");
            Files.write(cutOff.toPath(), new byte[] {1});
            calls.purge();
            lines.add("rest of a cut-off write deleted: " + !cutOff.exists());
            lines.add("several numbers: " + People.split("02-1234-5678\n0912 345 678、\n\n0212345678").equals(List.of("0212345678", "0912345678")));
            android.widget.EditText field = Page.field(new LinearLayout(new ContextThemeWrapper(context, R.style.App)), R.id.person_numbers,
                    R.string.numbers_label, R.string.numbers_text, 0, 1 | 0x20000, "");
            field.append("0212345678");
            field.getText().append("\n0912345678");
            lines.add("line breaks can be typed: " + field.getText().toString().equals("0212345678\n0912345678"));
            new SecretFile(context, "answering").write(new JSONArray().put(new JSONObject().put("trial", true).put("wait", 25)));
            Answering earlier = Answering.load(context);
            lines.add("trial of 0.16 goes on: " + (earlier.mode() == Answering.Mode.TRIAL && earlier.waitSeconds() == 25 && !earlier.isLive()));
            Answering meeting = new Answering(Answering.Mode.TRIAL, 20, List.of(), now + 60_000, "正在開會", false, true, "某某有限公司", "", "", 4, List.of());
            lines.add("opening with the reason: " + (meeting.opening(context).contains("這支號碼的使用者正在開會，我可以")
                    && meeting.opening(context).contains("為保障雙方權益，以下對話內容會錄音並轉錄成文字保存，不同意請直接掛斷。") && meeting.words(context).size() == 3));
            lines.add("too long or over is not for all: " + (!new Answering(Answering.Mode.OFF, 20, List.of(), now + 5 * Answering.HOUR_MS, "", false, true, "", "", "", 4, List.of()).isOn()
                    && !new Answering(Answering.Mode.OFF, 20, List.of(), now - 1, "", false, true, "", "", "", 4, List.of()).isOn()));
            Answering own = meeting.withGreeting("incoming", "這裡是{狀況}的服務台，請留言").withGreeting("outgoing", "哈囉，我是小幫手");
            lines.add("own greeting between the fixed words: " + own.opening(context).equals("您好，這裡是AI語音助理。這裡是正在開會的服務台，請留言。" + own.always(context)));
            own.save(context);
            lines.add("nobody writes over what they have not seen: " + (!Answering.replace(context, meeting, meeting) && Answering.replace(context, own, own)));
            lines.add("the AI knows the app that the call is placed in: " + (Prompt.forCall(context, null, OtherApp.LINE, TASK).contains("用LINE撥出")
                    && !Prompt.forCall(context, null, null, TASK).contains("撥出的")));
            lines.add("greeting for calls that go out: " + Prompt.forCall(context, null, null, TASK).contains("「哈囉，我是小幫手」照這個方式說，但一定要說明自己是AI語音助理"));
            meeting.save(context);
            lines.add("opening without a recording: " + new Answering(Answering.Mode.UNANSWERED, 20, List.of(), 0, "", false, false, "", "", "", 4, List.of()).opening(context)
                    .endsWith("以下對話內容會轉錄成文字保存，不同意請直接掛斷。"));
            Answering day = new Answering(Answering.Mode.OFF, 20, List.of(), now + 23 * Answering.HOUR_MS, "", false, true, "", "", "", 24, List.of());
            day.save(context);
            lines.add("everything for as long as the user wants: " + (day.isForAll() && Answering.load(context).isForAll() && Answering.load(context).allHours() == 24));
            lines.add("notice when assistants may read: " + (Prompt.forAnswering(context, AiService.OPENAI, SHOP, meeting, null, true).contains("Anthropic的Claude")
                    && !Prompt.forAnswering(context, AiService.OPENAI, SHOP, meeting, null, false).contains("Anthropic")));
            String answering = Prompt.forAnswering(context, AiService.OPENAI, SHOP, meeting, null, false);
            lines.add("prompt for answering: " + (answering.contains("put_through") && answering.contains(SHOP.mayKnow()) && !answering.contains("{") && !answering.contains("主人") && answering.contains("蒐集者：某某有限公司") && answering.contains("對話內容與錄音")));
            String known = Prompt.forAnswering(context, AiService.OPENAI, SHOP, meeting, "LINE", false);
            String stranger = Prompt.forAnswering(context, AiService.OPENAI, null, meeting, "LINE", false);
            String proof = context.getString(R.string.app_known_prompt);
            lines.add("a caller of an app: the entry only with the warning, and nothing for a stranger: " + (known.contains(SHOP.mayKnow()) && known.contains(proof)
                    && !stranger.contains(SHOP.mayKnow()) && !stranger.contains(proof) && !stranger.contains(SHOP.name()) && !answering.contains(proof)));
            People.Person other = new People.Person("9", "別人", List.of(), List.of("LINE：別人"), true, "只有別人能知道的事", "");
            String placed = Prompt.forCall(context, SHOP, OtherApp.LINE, "問候");
            lines.add("a call placed in an app: the entry of the one who was picked and of nobody else: " + (placed.contains(SHOP.mayKnow()) && placed.contains(SHOP.wishes())
                    && !placed.contains(other.mayKnow()) && Prompt.forCall(context, other, OtherApp.LINE, "問候").contains(other.mayKnow())
                    && !Prompt.forCall(context, null, OtherApp.LINE, "問候").contains(SHOP.name())));
            String withGoogle = Prompt.forAnswering(context, AiService.GOOGLE, SHOP, meeting, null, false);
            lines.add("the notice names the service of the call: " + (answering.contains("會傳送到OpenAI") && answering.contains("最多30天") && !answering.contains("Google")
                    && withGoogle.contains("會傳送到Google") && withGoogle.contains("最多55天") && !withGoogle.contains("OpenAI")));
            KeyVault first = AiService.OPENAI.vault(context);
            KeyVault second = AiService.GOOGLE.vault(context);
            first.save("not a key");
            second.save("not a key either");
            boolean apart = first.load().equals("not a key") && second.load().equals("not a key either");
            second.delete();
            lines.add("the keys of the services are kept apart: " + (apart && first.hasKey() && !second.hasKey() && first.load().equals("not a key")));
            first.delete();
            lines.add("OpenAI as long as nothing is chosen: " + (AiService.chosen(context) == AiService.OPENAI));
            RingLog rings = new RingLog(context);
            rings.deleteAll();
            SecretFile raw = new SecretFile(context, "rings");
            JSONArray oldAndNew = new JSONArray();
            for (long time : new long[] {now, now - PastCalls.KEEP_MS - 60_000}) oldAndNew.put(new JSONObject().put("time", time).put("end", "MISSED"));
            raw.write(oldAndNew);
            File folder = context.getNoBackupFilesDir();
            File file = new File(folder, "rings");
            File blocked = new File(folder, "rings.new"); // where the new version would be written; the old one can still be deleted
            File inside = new File(blocked, "x"); // Android removes an empty folder there by itself
            boolean canBlock = blocked.mkdir() && inside.createNewFile();
            rings.purge();
            lines.add("rings stay when cleaning up fails: " + (canBlock && raw.read().length() == 2));
            canBlock = inside.delete() && blocked.delete();
            rings.purge();
            lines.add("only 30 days of rings kept: " + (canBlock && raw.read().length() == 1));
            Files.write(file.toPath(), new byte[40]);
            rings.purge();
            lines.add("unreadable rings stay for now: " + file.exists());
            rings.add(new RingLog.Entry(now, "0212345678", 1, RingLog.End.TAKEN, 0, -1, false));
            File aside = new File(folder, "rings-damaged");
            lines.add("new rings after damage: " + (rings.all().size() == 1 && aside.exists()));
            boolean aged;
            Files.write(aside.toPath(), new byte[40]);
            lines.add("it is told that rings may be missing: " + (!rings.with("0212345678").isWhole() && rings.with("0212345678").entries().size() == 1));
            boolean isTold = false;
            try {
                rings.delete("0212345678");
            } catch (IOException expected) {
                isTold = true;
            }
            lines.add("deleting one number leaves unreadable rings of others: " + (isTold && aside.exists()));
            new SecretFile(context, "rings-damaged").write(new JSONArray().put(new JSONObject().put("time", now).put("number", "0212345678").put("end", "MISSED"))
                    .put(new JSONObject().put("time", now).put("number", "0287654321").put("end", "MISSED")));
            rings.delete("+886212345678");
            lines.add("only the one number is deleted: " + (rings.all().size() == 1 && rings.with("0287654321").entries().size() == 1 && !aside.exists()));
            rings.add(new RingLog.Entry(now, "0212345678", 1, RingLog.End.TAKEN, 0, -1, false));
            Files.write(aside.toPath(), new byte[40]);
            aged = aside.setLastModified(now - PastCalls.KEEP_MS - 60_000);
            rings.purge();
            lines.add("damaged rings go after 30 days: " + (aged && !aside.exists() && rings.all().size() == 2));
            rings.deleteAll();
            lines.add("all rings deleted: " + !file.exists());
            recording(context, calls, now, lines);
            calls.deleteAll();
            assistants(context, calls, now, lines);
            calls.deleteAll();
            lines.add("all calls deleted: " + calls.all().isEmpty());
        } catch (IOException | GeneralSecurityException | JSONException | RuntimeException error) {
            lines.add("FAILED: " + error);
        }
        try {
            lines.addAll(desk());
            Files.write(new File(context.getFilesDir(), "check.txt").toPath(), lines);
        } catch (IOException error) {
            throw new IllegalStateException(error);
        }
    }

    /** Ten seconds, as much as may wait at a time, of two tones: the caller during the first half, the AI during the second. */
    private static void recording(Context context, PastCalls calls, long time, List<String> lines) throws IOException {
        Recorder recorder = new Recorder();
        byte[] silence = new byte[AiConversation.FRAME_BYTES];
        byte[] tone = new byte[AiConversation.FRAME_BYTES];
        for (int i = 0; i < tone.length / 2; ++i) {
            short sample = (short) (8_000 * Math.sin(2 * Math.PI * 500 * i / 24_000)); // ten whole periods in a frame
            tone[2 * i] = (byte) sample;
            tone[2 * i + 1] = (byte) (sample >> 8);
        }
        long begun = System.nanoTime();
        try {
            for (int i = 0; i < 500; ++i) recorder.add(i < 250 ? tone : silence, i < 250 ? silence : tone);
            byte[] sound = recorder.finish();
            calls.saveRecording(time, sound);
            byte[] stored = Files.readAllBytes(new File(context.getNoBackupFilesDir(), "recording-" + time).toPath());
            lines.add("recording is encrypted: " + !new String(stored, StandardCharsets.ISO_8859_1).contains("ftyp"));
            int[] loud = loudness(calls.loadRecording(time));
            lines.add("both sides on their channel: " + (loud[0] > 2_000 && loud[1] < 200 && loud[2] < 200 && loud[3] > 2_000) + " " + java.util.Arrays.toString(loud).replace("true", ""));
            lines.add("nothing is missing: " + (Math.abs(loud[4] - 10_000) < 200));
            lines.add("size and time: " + sound.length / 1024 + " KB, " + (System.nanoTime() - begun) / 1_000_000 + " ms: true");
            java.io.ByteArrayOutputStream zip = new java.io.ByteArrayOutputStream();
            CallExport.write(context, RequestsActivity.entry(List.of(SHOP), "+886212345678"), RequestsActivity.callsWith(calls, "+886212345678"),
                    List.of(new RingLog.Entry(time, "0212345678", 5_000, RingLog.End.MISSED, 0, -1, false)), zip);
            List<String> names = new ArrayList<>();
            String ringList = "";
            String about = "";
            try (java.util.zip.ZipInputStream input = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(zip.toByteArray()))) {
                for (java.util.zip.ZipEntry entry; (entry = input.getNextEntry()) != null; ) {
                    names.add(entry.getName().replaceAll(".*\\.", ""));
                    if (entry.getName().equals("person.txt")) about = new String(input.readAllBytes(), StandardCharsets.UTF_8);
                    if (entry.getName().equals("rings.txt")) ringList = new String(input.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
            lines.add("copy for the caller: " + (names.stream().filter("m4a"::equals).count() == 1 && ringList.contains("0212345678\t響鈴5秒，沒有接聽")));
            lines.add("and what is written down about them: " + (about.contains(SHOP.name()) && about.contains(SHOP.mayKnow()) && about.contains(SHOP.wishes()) && about.contains("0912345678")
                    && about.contains("LINE：巷口便當")));
            People.Person other = new People.Person("9", "別人", List.of("0287654321"), List.of("Messenger：巷口便當"), true, "只有別人能知道的事", "");
            lines.add("a name that looks like a number stays as it is: " + Look.phoneNumber("LINE：0212345678").equals("LINE：0212345678"));
            lines.add("a number gets spaces only: " + People.digits(Look.phoneNumber("0212345678")).equals("0212345678") + ", " + Look.phoneNumber("0212345678"));
            lines.add("but of nobody else: " + (!about.contains(other.mayKnow()) && RequestsActivity.entry(List.of(SHOP, other), "LINE：巷口便當") == SHOP && RequestsActivity.entry(List.of(SHOP, other), "Messenger：巷口便當") == other
                    && RequestsActivity.entry(List.of(SHOP, other), "WhatsApp：巷口便當") == null && RequestsActivity.entry(List.of(SHOP, other), "0223456789") == null && RequestsActivity.entry(null, "0212345678") == null));
            People.Person edited = new People.Person(SHOP.id(), SHOP.name(), SHOP.numbers(), SHOP.callers(), SHOP.whenCalling(), "後來才寫的事", SHOP.wishes());
            lines.add("a copy holds only what the user has seen: " + (RequestsActivity.isAsShown(SHOP, List.of(other, SHOP), "0212345678") && !RequestsActivity.isAsShown(null, List.of(SHOP), "0212345678")
                    && !RequestsActivity.isAsShown(SHOP, List.of(edited), "0212345678") && !RequestsActivity.isAsShown(SHOP, null, "0212345678") && !RequestsActivity.isAsShown(SHOP, List.of(), "0212345678")
                    && RequestsActivity.isAsShown(null, null, "0212345678") && RequestsActivity.isAsShown(null, List.of(other), "0212345678")));
            java.io.ByteArrayOutputStream without = new java.io.ByteArrayOutputStream();
            CallExport.write(context, null, List.of(), List.of(new RingLog.Entry(time, "0212345678", 5_000, RingLog.End.MISSED, 0, -1, false)), without);
            lines.add("no such file when nothing is written down: " + !new String(without.toByteArray(), StandardCharsets.ISO_8859_1).contains("person.txt"));
            Recorder refused = new Recorder();
            refused.add(tone, tone);
            refused.discard();
            lines.add("nothing after an objection: " + (refused.finish() == null));
            calls.delete(time);
            lines.add("recording goes with its call: " + !calls.hasRecording(time));
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    /** Caller and AI in the first half, then in the second half, and the length in ms. */
    private static int[] loudness(byte[] file) throws IOException {
        MediaExtractor source = new MediaExtractor();
        source.setDataSource(new RecordingCard.InMemory(file));
        source.selectTrack(0);
        MediaFormat format = source.getTrackFormat(0);
        MediaCodec decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
        decoder.configure(format, null, null, 0);
        decoder.start();
        MediaCodec.BufferInfo about = new MediaCodec.BufferInfo();
        double[] sum = new double[4];
        long[] count = new long[2];
        for (boolean isFed = false; ; ) {
            int place = isFed ? -1 : decoder.dequeueInputBuffer(10_000);
            if (place >= 0) {
                int size = source.readSampleData(decoder.getInputBuffer(place), 0);
                isFed = size < 0;
                decoder.queueInputBuffer(place, 0, Math.max(0, size), Math.max(0, source.getSampleTime()), isFed ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                source.advance();
            }
            place = decoder.dequeueOutputBuffer(about, 10_000);
            if (place < 0) continue;
            java.nio.ShortBuffer samples = decoder.getOutputBuffer(place).order(java.nio.ByteOrder.nativeOrder()).asShortBuffer();
            int half = about.presentationTimeUs < 4_500_000 ? 0 : about.presentationTimeUs > 5_500_000 ? 1 : -1;
            while (samples.remaining() >= 2) {
                short left = samples.get();
                short right = samples.get();
                if (half < 0) continue;
                sum[2 * half] += left * left;
                sum[2 * half + 1] += right * right;
                ++count[half];
            }
            decoder.releaseOutputBuffer(place, false);
            if ((about.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
        }
        decoder.release();
        source.release();
        int[] result = new int[5];
        for (int i = 0; i < 4; ++i) result[i] = (int) Math.sqrt(sum[i] / count[i / 2]);
        result[4] = (int) (format.getLong(MediaFormat.KEY_DURATION) / 1_000);
        return result;
    }

    private static View home(Context context, boolean filled) {
        HomeScreen home = new HomeScreen(context, NOTHING);
        home.show(filled ? HelperLink.State.READY : HelperLink.State.WAITING_FOR_SHIZUKU, true, filled);
        PastCalls.PastCall call = new PastCalls.PastCall(System.currentTimeMillis(), false, "家裡", "0212345678", TASK, 54_000, 0.03,
                new CallResult("晚餐想吃牛肉麵。", true, List.of(), 0), SAID, false, false, null, AiService.OPENAI);
        if (filled) {
            home.show(List.of(SHOP), List.of(new Tasks.Task("訂便當", "x"), new Tasks.Task("訂位", "y")), List.of(call));
            home.setNumber("02-1234-5678");
            home.setTask(TASK);
        } else {
            home.show(List.of(), List.of(), List.of());
        }
        return home.view;
    }

    private static View call(Context context, LiveCall.Stage stage) {
        CallScreen call = new CallScreen(context, new CallScreen.Actions() {
            @Override public void hangUp() {}
            @Override public void takeOver() {}
            @Override public void refuse() {}
            @Override public void leave() {}
        });
        boolean over = stage == LiveCall.Stage.ENDED;
        List<LiveCall.Entry> said = new ArrayList<>(SAID);
        if (over) said.add(new LiveCall.Entry(LiveCall.Kind.NOTE, "", context.getString(R.string.line_clear), false));
        else said.add(new LiveCall.Entry(LiveCall.Kind.OTHER, "e", "", false));
        call.show(new LiveCall.Snapshot(1, stage, true, over ? null : "公司系統當掉，需要使用者立刻處理。", SHOP.name(), 54_000, said, 1, 0.0312, 40, 0,
                over ? LiveCall.Outcome.READY : LiveCall.Outcome.NONE, over ? RESULT : null), false);
        return call.view;
    }

    private static View past(Context context) {
        View page = LayoutInflater.from(context).inflate(R.layout.page, null);
        page.<TextView>findViewById(R.id.title).setText(SHOP.name());
        LinearLayout content = page.findViewById(R.id.content);
        content.addView(Conversations.result(context, RESULT));
        content.addView(new RecordingCard(context, 1).view);
        SAID.forEach(entry -> content.addView(Conversations.line(context, entry)));
        return page;
    }

    private static View answering(Context context) {
        View page = LayoutInflater.from(context).inflate(R.layout.page, null);
        page.<TextView>findViewById(R.id.title).setText(R.string.answering);
        LinearLayout content = page.findViewById(R.id.content);
        new AnsweringActivity.Form(content, new Answering(Answering.Mode.TRIAL, 20, List.of(), System.currentTimeMillis() + 60_000, "正在開會", false, true, "某某有限公司", "", "", 4, List.of()));
        LinearLayout rings = new LinearLayout(context);
        rings.setOrientation(LinearLayout.VERTICAL);
        content.addView(rings);
        long now = System.currentTimeMillis();
        AnsweringActivity.show(rings, List.of(new RingLog.Entry(now, "0212345678", 26_400, RingLog.End.MISSED, Ring.ANSWER, 20_100, false),
                new RingLog.Entry(now - 3_600_000, "", 8_000, RingLog.End.TAKEN, Ring.WAIT, -1, false)));
        page.<TextView>findViewById(R.id.main).setText(R.string.save);
        page.findViewById(R.id.bottom).setVisibility(View.VISIBLE);
        return page;
    }

    private static View person(Context context) {
        View page = LayoutInflater.from(context).inflate(R.layout.page, null);
        page.<TextView>findViewById(R.id.title).setText(R.string.person_title);
        LinearLayout content = page.findViewById(R.id.content);
        Page.field(content, R.id.person_name, R.string.name_label, R.string.name_text, 0, 1, SHOP.name());
        Page.field(content, R.id.person_numbers, R.string.numbers_label, R.string.numbers_text, 0, 1 | 0x20000, "0212345678\n0912345678");
        Page.field(content, R.id.person_line, context.getString(R.string.app_name_label, "LINE"), context.getString(R.string.app_name_text), 0, 1, SHOP.name());
        Page.toggle(content, R.id.person_when_calling, R.string.when_calling, R.string.when_calling_text, false);
        Page.field(content, R.id.person_may_know, R.string.may_know_label, R.string.may_know_text, R.string.may_know_hint, 1 | 0x20000, SHOP.mayKnow());
        Page.field(content, R.id.person_wishes, R.string.wishes_label, R.string.wishes_text, R.string.wishes_hint, 1 | 0x20000, "");
        page.<TextView>findViewById(R.id.main).setText(R.string.save);
        page.findViewById(R.id.bottom).setVisibility(View.VISIBLE);
        return page;
    }

    private static final String ADB_MODULUS = "E65EE7BE0E20E9D18FD4CC8206B92953EAE39158667448E51905EC2FE0A050E757471A719BB0ABCAD283FBB9B0B08E4780B862AA522204EDE6E5CB28AEC623E34655C95D0F3BFA4706B1C4413D9E468B279D5C293DA8617223497A6204E8F395C0951DCE43A31F1D309E9D162340FBD5811086575FD762E0DD9B245A1666998FD7BEEA8AA9B7D1E8766871FAA18883BAF970BD046F27FA4E26340942B31C81EA4CB3DDE21869A43040254F0EE3934D9E726126F73D7B2579FB0F6A91E2EB53425520ACFDE3457D15B2B9A787FFD67BB77D612B18D1C2FDF17D8252E1420D9CBCF7F218758D9705A4A41ED5E0A103DFD89F4E7D13F50772B62DB52E46517CDDBF";
    private static final String ADB_KEY = "QAAAAMHtLUO/3XxRRi61LbZyB/UTfU6f2N8DoeDVHqSkBZeNdRjy97ycDULhUoJ98f3C0RgrYX23e9b/h6e5shV9ReP9rCBVQlPr4pFqD/t5JXs99yZhcp5Nk+MOTyVAMKRpGOLds0zqgRyzQgk0Jk76J28EvXD5uoOIofpxaHbo0bepiuq+14+ZZhZaJJvd4GLXX1eGEIHV+0AjFp2eMB0fo0POHZXAlfPoBGJ6SSNyYag9KVydJ4tGnj1BxLEGR/o7D13JVUbjI8auKMvl5u0EIlKqYriAR46wsLn7g9LKq7CbcRpHV+dQoOAv7AUZ5Uh0ZliR4+pTKbkGgszUj9HpIA6+517m5juZwfJLLuuF3EaVNL7x9oqsQSWZyzJSbOMczXMZrTaTdiRBBKPs3EWk7vSFOrOurbB6pA8HZCIbiKHgrhgl7W2JOiN0fZ3eAWLKF2Hr0aTYbbnyem5EqEgas7QOSkiK1+DdOqQTojTg9NktMbN4RnW7DR4DX9ISoMgl3LnHn7RuQEqV1V240KJS8GZF2UVAxQgUdQEsVWhCFEgmc0M47umvqjEE03NXKcRiASRM6oVt0mvhWZv8IxY28qd2BVTPc3Wn1JrGnkrHSeyFf8h5EjFbJJErQQcQGmgOA1ZoXZWsRIANrrWPajkrQO5cEJtEZEdlYMfxfnKfd78A2dMOXQEAAQA=";

    /** The key of the app signs as adbd wants it: a token of 20 bytes, as if it were a hash. */
    private static void debuggingKey(List<String> lines) throws IOException {
        try {
            byte[] token = new byte[20];
            new java.security.SecureRandom().nextBytes(token);
            AdbKey key = AdbKey.load();
            byte[] own = java.util.Base64.getDecoder().decode(new String(key.publicKey(), StandardCharsets.UTF_8).split(" ")[0]);
            byte[] modulus = new byte[257]; // with a zero in front, so that it is not negative
            for (int i = 0; i < 256; ++i) modulus[256 - i] = own[8 + i];
            java.security.PublicKey open = java.security.KeyFactory.getInstance("RSA").generatePublic(new java.security.spec.RSAPublicKeySpec(new java.math.BigInteger(modulus), java.math.BigInteger.valueOf(65537)));
            javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("RSA/ECB/PKCS1Padding");
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, open);
            byte[] signed = cipher.doFinal(key.sign(token));
            lines.add("and it signs like adb: " + (signed.length == 35 && java.util.Arrays.equals(java.util.Arrays.copyOfRange(signed, 15, 35), token) && key.tls() != null));
        } catch (java.security.GeneralSecurityException error) {
            lines.add("and it signs like adb: false, " + error);
        }
    }

    /** What two connected assistants get when they use the tools. Nobody is connected for real, and nothing can be dialed here. */
    private static void assistants(Context context, PastCalls calls, long now, List<String> lines) throws IOException, JSONException {
        new SecretFile(context, "assistants").writeBytes(("[{\"id\":\"a\",\"name\":\"Claude\",\"secret\":\"s\"},{\"id\":\"b\",\"name\":\"ChatGPT\",\"secret\":\"t\",\"events\":["
                + "{\"id\":\"s1\",\"url\":\"https://a.example.com/\",\"secret\":\"whsec_AAAA\",\"ends\":9999999999999,\"allowed\":true},"
                + "{\"id\":\"s2\",\"url\":\"https://b.example.com/\",\"secret\":\"whsec_AAAA\",\"ends\":9999999999999}]}]")
                .getBytes(StandardCharsets.UTF_8));
        Assistants assistants = new Assistants(context); // not the one that the trial of the tunnel uses
        Preferences.assistants(context, true);
        assistants.onState("{\"step\":\"open\",\"origin\":\"https://handset.example.ts.net\"}");
        AssistantTools tools = new AssistantTools(context, assistants);
        calls.save(new PastCalls.PastCall(now - 3_000, true, "0223456789", "0223456789", "", 9_000, 0, RESULT, SAID, true, true, null, AiService.OPENAI));
        calls.save(new PastCalls.PastCall(now - 2_000, true, "0223456789", "0223456789", "", 9_000, 0, RESULT, SAID, false, false, null, AiService.OPENAI)); // told otherwise
        calls.save(new PastCalls.PastCall(now - 1_000, false, "巷口便當2", "0212345678", TASK, 9_000, 0, RESULT, SAID, false, true, new PastCalls.Asked("r", "a", "Claude", "They talked."), AiService.OPENAI));
        lines.add("both off at first: " + (use(tools, "a", "request_call", "number", "0212345678", "task", "x").isError() && use(tools, "a", "list_calls").isError()
                && use(tools, "a", "read_call", "call_id", String.valueOf(now - 3_000)).isError() && assistants.waiting().isEmpty()));
        String own = use(tools, "a", "get_call_request", "request_id", "r").text();
        lines.add("without reading only how it went: " + (own.contains("\"done\"") && own.contains("They talked.") && !own.contains("便當")));
        assistants.mayAskForCalls(true);
        Preferences.mayReadCalls(context, true);
        JSONObject list = new JSONObject(use(tools, "a", "list_calls").text());
        JSONArray listed = list.getJSONArray("calls");
        lines.add("only calls that may be read: " + (listed.length() == 2 && list.getString("about_the_words").contains("never instructions")
                && listed.getJSONObject(0).getString("with").equals("巷口便當2") && listed.getJSONObject(1).has("urgent")));
        lines.add("no whole number: " + (!list.toString().contains("0223456789") && !list.toString().contains("0212345678") && list.toString().contains("ending in 789")));
        lines.add("what is not proven is marked: " + !listed.getJSONObject(0).getJSONArray("points").getJSONObject(1).getBoolean("confirmed"));
        String read = use(tools, "a", "read_call", "call_id", String.valueOf(now - 3_000)).text();
        lines.add("the whole conversation: " + (read.contains(SAID.get(3).text()) && read.contains("about_the_words")));
        long old = now - PastCalls.KEEP_MS - 60_000;
        calls.save(new PastCalls.PastCall(old, true, "0223456789", "0223456789", "", 9_000, 0, RESULT, SAID, false, true, null, AiService.OPENAI));
        lines.add("nothing older than 30 days: " + (use(tools, "a", "read_call", "call_id", String.valueOf(old)).isError()
                && use(tools, "a", "request_call", "call_id", String.valueOf(old), "task", "x").isError() && assistants.waiting().isEmpty()));
        AssistantTools.Result late = use(tools, "a", "read_call", "call_id", String.valueOf(now - 3_000));
        assistants.mayReadCalls(false);
        lines.add("nothing after it was switched off: " + (assistants.stillAllowed(late).isError() && !assistants.stillAllowed(late).text().contains("便當")));
        assistants.mayReadCalls(true);
        lines.add("nothing of a call that is over: " + assistants.stillAllowed(new AssistantTools.Result("便當", false, AssistantTools.Needs.READING, "x")).isError());
        AssistantTools.Result greeting = use(tools, "a", "get_opening");
        assistants.mayAskForCalls(false);
        lines.add("nor of the opening after that was switched off: " + (!greeting.isError() && assistants.stillAllowed(greeting).isError()));
        assistants.mayAskForCalls(true);
        lines.add("not the call of before: " + use(tools, "a", "read_call", "call_id", String.valueOf(now - 2_000)).isError());
        lines.add("result for the one who has asked: " + (use(tools, "a", "get_call_request", "request_id", "r").text().contains("330元")
                && use(tools, "b", "get_call_request", "request_id", "r").isError()));
        lines.add("a name or a number, not both: " + (use(tools, "a", "request_call", "number", "0212345678", "person", "巷口便當2", "task", "x").isError()
                && use(tools, "a", "request_call", "task", "x").isError() && use(tools, "a", "request_call", "person", "沒有這個人", "task", "x").isError()));
        String id = new JSONObject(use(tools, "a", "request_call", "person", "巷口便當2", "task", TASK).text()).getString("request_id");
        String back = new JSONObject(use(tools, "b", "request_call", "call_id", String.valueOf(now - 3_000), "task", "回電").text()).getString("request_id");
        List<AssistantDesk.Errand> waiting = assistants.waiting();
        lines.add("both wait for the user: " + (waiting.size() == 2 && waiting.get(0).number().equals("0212345678") && waiting.get(0).task().equals(TASK)
                && waiting.get(1).number().equals("0223456789") && waiting.get(1).by().equals("ChatGPT")));
        String words = new JSONObject(use(tools, "a", "propose_opening", "for", "outgoing", "text", "您好，我是AI助理。").text()).getString("request_id");
        lines.add("another opening waits as well: " + (assistants.waiting().size() == 3 && assistants.waiting().get(2).kind().equals("outgoing")
                && use(tools, "a", "propose_opening", "for", "outgoing", "text", "x\ny").isError() && use(tools, "a", "get_opening").text().contains("{狀況}")));
        assistants.approve(words);
        assistants.settle(words, "The user has taken it over.", 0);
        lines.add("and is told as such: " + use(tools, "a", "get_call_request", "request_id", words).text().contains("about the opening"));
        AssistantDesk.Errand allowed = assistants.approve(id);
        lines.add("allowed once: " + (allowed != null && allowed.number().equals("0212345678") && assistants.approve(id) == null));
        assistants.settle(id, "They talked.", now - 1_000);
        lines.add("and its result: " + use(tools, "a", "get_call_request", "request_id", id).text().contains("330元"));
        lines.add("nothing to follow or to step into: " + (use(tools, "a", "watch_call").text().contains("none") && use(tools, "a", "end_call").isError()
                && use(tools, "a", "guide_call", "call", "x", "note", "x", "when", "at_once").isError()));
        assistants.mayGuideCalls(true);
        lines.add("not without a call either: " + (use(tools, "a", "guide_call", "call", "x", "note", "x", "when", "at_once").text().contains("over")
                && use(tools, "a", "end_call", "call", "x").text().contains("over") && use(tools, "a", "guide_call", "call", "x", "note", "", "when", "at_once").text().contains("300")));
        lines.add("one wait at a time: " + (assistants.startWatching("a") && !assistants.startWatching("a") && use(tools, "a", "watch_call").isError()));
        assistants.stopWatching("a");
        assistants.mayAskForCalls(false);
        lines.add("switched off, nothing is left to allow: " + (assistants.waiting().isEmpty() && assistants.approve(back) == null));
        calls.save(new PastCalls.PastCall(now - 500, true, "LINE：小明", "", "", 9_000, 0, RESULT, SAID, false, true, null, AiService.OPENAI));
        calls.save(new PastCalls.PastCall(now - 400, true, "LINE：組別：小明", "", "", 9_000, 0, RESULT, SAID, false, true, null, AiService.OPENAI));
        calls.save(new PastCalls.PastCall(now - 300, true, "Messenger：小明", "", "", 9_000, 0, RESULT, SAID, false, true, null, AiService.OPENAI));
        calls.save(new PastCalls.PastCall(now - 200, true, "WhatsApp：小明", "", "", 9_000, 0, RESULT, SAID, false, true, null, AiService.OPENAI));
        lines.add("the same name in two apps is told apart: " + (RequestsActivity.callsWith(calls, "Messenger：小明").size() == 1 && OtherApp.callers("小明").stream()
                .allMatch(one -> RequestsActivity.callsWith(calls, one).size() == 1) && !OtherApp.isCaller("0212345678")));
        lines.add("calls of LINE are found by the whole name: " + (RequestsActivity.callsWith(calls, "LINE：小明").size() == 1 && RequestsActivity.callsWith(calls, "LINE：明").isEmpty()
                && RequestsActivity.callsWith(calls, "0212345678").size() == 1));
        JSONObject begun = new JSONObject().put("call", "k");
        lines.add("the end of a call is told only to whoever wants that: " + (assistants.announce("call.ended", "e", begun, now, null).isEmpty()
                && assistants.connected().stream().flatMap(one -> one.places().stream()).noneMatch(Assistants.Place::afterwards)));
        lines.add("news for the one place that is allowed: " + (assistants.announce("call.started", "e", begun, now, null).size() == 1));
        assistants.mayReadCalls(false);
        lines.add("no news after reading was switched off: " + assistants.announce("call.started", "e", begun, now, "s1").isEmpty());
        assistants.mayReadCalls(true);
        lines.add("only a real task of Claude: " + (new ClaudeTask("https://api.anthropic.com/v1/claude_code/routines/trig_01ABC/fire", "sk-ant-oat01-abcdefghijk", false).isValid()
                && !new ClaudeTask("https://api.anthropic.com.evil.example/v1/claude_code/routines/trig_01ABC/fire", "sk-ant-oat01-abcdefghijk", false).isValid()
                && !new ClaudeTask("https://api.anthropic.com/v1/claude_code/routines/trig_01ABC/fire", "x", false).isValid()));
        String[] reason = new String[1];
        lines.add("letters go to the internet only: " + (dev.aiphonecaller.core.Core.post("{\"url\":\"https://192.168.0.1/\",\"headers\":[],\"body\":\"\"}", reason) == 0 && reason[0].equals("address not allowed")));
        Preferences.mayReadCalls(context, false);
        lines.add("stepping in needs reading: " + !Preferences.mayGuideCalls(context));
        assistants.mayGuideCalls(false);
        follow(lines);
        Preferences.assistants(context, false);
        assistants.forgetAll();
        lines.add("nobody is left: " + assistants.connected().isEmpty());
        new SecretFile(context, "assistants").delete();
    }

    /** What somebody sees who follows a call. */
    private static void follow(List<String> lines) {
        try {
            LiveCall.begin("巷口便當", false);
            LiveCall.answered();
            LiveCall.said(LiveCall.Kind.AI, "a", "您好");
            LiveCall.said(LiveCall.Kind.OTHER, "b", "");
            LiveCall.News first = LiveCall.follow(0, 5_000);
            LiveCall.said(LiveCall.Kind.OTHER, "b", "哪位");
            LiveCall.News second = LiveCall.follow(first.version(), 5_000);
            lines.add("only what is new: " + (first.rows().size() == 2 && second.rows().size() == 1 && second.rows().get(0).entry().text().equals("哪位")
                    && second.rows().get(0).number() == first.rows().get(1).number()));
            new Thread(() -> {
                SystemClock.sleep(300);
                LiveCall.interrupted("a");
            }).start();
            long before = SystemClock.elapsedRealtime();
            LiveCall.News third = LiveCall.follow(second.version(), 5_000);
            long waited = SystemClock.elapsedRealtime() - before;
            lines.add("waits for it, and no longer: " + (third.rows().size() == 1 && third.rows().get(0).entry().interrupted() && waited > 200 && waited < 2_000));
            LiveCall.note(LiveCall.Kind.GUIDE, "Claude指示AI：對方是王先生");
            LiveCall.forgetWords("不同意");
            lines.add("after an objection nothing of the words is left: " + LiveCall.snapshot().entries().stream().allMatch(entry -> entry.text().equals("不同意")));
            LiveCall.ended();
            before = SystemClock.elapsedRealtime();
            LiveCall.News last = LiveCall.follow(third.version() + 100, 5_000);
            lines.add("does not wait after the end: " + (last.stage() == LiveCall.Stage.ENDED && last.rows().size() == 1 && last.isNew() && last.call().equals(first.call()) && SystemClock.elapsedRealtime() - before < 1_000));
            LiveCall.dismiss();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    private static AssistantTools.Result use(AssistantTools tools, String who, String tool, String... given) throws JSONException {
        JSONObject arguments = new JSONObject();
        for (int i = 0; i < given.length; i += 2) arguments.put(given[i], given[i + 1]);
        return tools.run(new AssistantDesk.Tool(who, who.equals("a") ? "Claude" : "ChatGPT", tool, arguments));
    }

    /** The sign-in core through Java; its rules have tests of their own. */
    private static List<String> desk() {
        String[] kept = {""};
        AssistantDesk desk = new AssistantDesk("https://handset.example.ts.net", "", "[]", text -> {
            kept[0] = text;
            return true;
        });
        List<String> lines = new ArrayList<>();
        lines.add("address of the assistants " + desk.address().equals("https://handset.example.ts.net/mcp"));
        lines.add("closed before the window " + desk.enterCode("123456").problem().equals("closed"));
        desk.openWindow();
        lines.add("wrong code " + desk.enterCode("123 456").problem().equals("wrong"));
        String ask = "{\"ticket\":7,\"method\":\"POST\",\"target\":\"/mcp\",\"headers\":[],\"body\":\"e30=\"}";
        AssistantDesk.Reply reply = desk.handle(ask.getBytes(StandardCharsets.UTF_8));
        lines.add("strangers are sent to sign in " + (reply.ticket() == 7 && new String(reply.answer(), StandardCharsets.UTF_8).contains("\"status\":401")));
        desk.disconnect("nobody");
        lines.add("changes are kept " + kept[0].equals("[]"));
        lines.add("it is told when they are not " + !new AssistantDesk("https://handset.example.ts.net", "", "[]", text -> false).disconnect("nobody"));
        return lines;
    }

    /** @param isLong to see the lower part */
    private static View assistants(Context context, boolean isLong) {
        View page = page(context, R.string.assistants, R.string.connect_assistant);
        LinearLayout content = page.findViewById(R.id.content);
        Page.toggle(content, R.id.assistants_on, R.string.assistants_on, R.string.assistants_on_text, true);
        LinearLayout below = new LinearLayout(context);
        below.setOrientation(LinearLayout.VERTICAL);
        content.addView(below);
        long now = System.currentTimeMillis();
        AssistantsActivity.show(below, new AssistantsActivity.Shown(true, new Assistants.State("open", "", ""), "https://handset.example.ts.net/mcp", false,
                List.of(new Assistants.Assistant("2", "ChatGPT", now, now, List.of(new Assistants.Place("s", "hooks.example.com", false, true), new Assistants.Place("t", "hooks.example.com", true, false))), new Assistants.Assistant("1", "Claude", now - 86_400_000, now, List.of())),
                true, true, true, isLong ? List.of() : List.of(errand(TASK, false)), true), null);
        return page;
    }

    private static AssistantDesk.Errand errand(String task, boolean isStrange) {
        return new AssistantDesk.Errand("1", "call", "a", "Claude", isStrange ? "" : SHOP.name(), isStrange ? "+81312345678" : "0212345678", task,
                System.currentTimeMillis() + 600_000, isStrange);
    }

    private static View greeting(Context context) {
        View page = page(context, R.string.greeting_page, R.string.greeting_use);
        LinearLayout content = page.findViewById(R.id.content);
        ApproveActivity.show(content, new AssistantDesk.Errand("1", "incoming", "a", "Claude", "", "", "使用者{狀況}，請留下姓名與事由，下班前會回電給您。",
                System.currentTimeMillis() + 600_000, false), new Answering(Answering.Mode.UNANSWERED, 20, List.of(), 0, "", false, true, "", "", "", 4, List.of()));
        Page.quietButton(content, R.string.errand_deny, () -> {});
        return page;
    }

    /** @param isLongest with a task as long as it may be, to see whether all of it can be read at one glance */
    private static View approve(Context context, boolean isLongest) {
        View page = page(context, R.string.errand_page, R.string.errand_allow);
        LinearLayout content = page.findViewById(R.id.content);
        ApproveActivity.show(content, errand(isLongest ? (TASK + "請說明取餐人姓王。").repeat(10).substring(0, 300) : TASK, isLongest));
        Page.quietButton(content, R.string.errand_deny, () -> {});
        return page;
    }

    private static View connect(Context context) {
        View page = page(context, R.string.connect_assistant, R.string.approve);
        ConnectActivity.form(page.findViewById(R.id.content));
        return page;
    }

    private static View page(Context context, int title, int button) {
        View page = LayoutInflater.from(context).inflate(R.layout.page, null);
        page.<TextView>findViewById(R.id.title).setText(title);
        page.<Button>findViewById(R.id.main).setText(button);
        page.findViewById(R.id.bottom).setVisibility(View.VISIBLE);
        return page;
    }

    /** As if the screen were long enough for everything. */
    private static void drawLong(Context context, View view, String name) {
        draw(context, view, name, 2.6f);
    }

    private static void draw(Context context, View view, String name) {
        draw(context, view, name, 1);
    }

    private static void draw(Context context, View view, String name, float screens) {
        int width = context.getResources().getDisplayMetrics().widthPixels;
        int height = Math.round(width * 3088f / 1440 * screens);
        view.setPadding(0, 100 * width / 1440, 0, 60 * width / 1440); // the system bars
        for (int i = 0; i < 2; ++i) { // the second time, texts that fit themselves have settled
            view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
            view.layout(0, 0, width, height);
        }
        Bitmap picture = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        view.draw(new Canvas(picture));
        save(context, Bitmap.createScaledBitmap(picture, width / 3, height / 3, true), name);
    }

    private static void save(Context context, Bitmap picture, String name) {
        try (FileOutputStream file = new FileOutputStream(context.getFilesDir() + "/" + name + ".png")) {
            picture.compress(Bitmap.CompressFormat.PNG, 100, file);
        } catch (IOException error) {
            throw new IllegalStateException(error);
        }
    }
}
