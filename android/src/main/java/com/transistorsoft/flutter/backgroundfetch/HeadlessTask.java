package com.transistorsoft.flutter.backgroundfetch;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import android.util.Log;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;

import com.transistorsoft.tsbackgroundfetch.BGTask;
import com.transistorsoft.tsbackgroundfetch.BackgroundFetch;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import io.flutter.embedding.engine.FlutterEngine;
import io.flutter.embedding.engine.dart.DartExecutor;
import io.flutter.embedding.engine.loader.ApplicationInfoLoader;
import io.flutter.embedding.engine.loader.FlutterApplicationInfo;
import io.flutter.plugin.common.JSONMethodCodec;
import io.flutter.plugin.common.MethodCall;
import io.flutter.plugin.common.MethodChannel;
import io.flutter.view.FlutterCallbackInformation;

@Keep
public class HeadlessTask implements MethodChannel.MethodCallHandler, Runnable {
    private static final String KEY_REGISTRATION_CALLBACK_ID    = "registrationCallbackId";
    private static final String KEY_CLIENT_CALLBACK_ID          = "clientCallbackId";
    private static final String METHOD_CHANNEL_NAME             = BackgroundFetchModule.PLUGIN_ID + "/headless";
    private static final String ACTION_INITIALIZED              = "initialized";
    private Context mContext;
    private static FlutterEngine sBackgroundFlutterEngine;

    private static final AtomicBoolean sHeadlessTaskRegistered = new AtomicBoolean(false);

    private static MethodChannel sDispatchChannel;

    private long mRegistrationCallbackId;
    private long mClientCallbackId;
    private BGTask mTask;
    // (WO-014) The engine this task started, if any.  Only that task is the dispatch channel's handler, so only it
    // receives that engine's "initialized"; initialize() checks the engine is still the live one.
    private FlutterEngine mEngine;

    private static final List<OnInitializedCallback> sOnInitializedListeners = new ArrayList<>();

    // Called by BackgroundFetchModule
    static boolean register(final Context context, final List<Object> callbacks) {
        BackgroundFetch.getThreadPool().execute(new RegistrationTask(context, callbacks));
        return true;
    }

    /**
     * Destroy the background {@link FlutterEngine} spawned for headless-task
     * execution.  Called when the main Activity re-attaches — the headless
     * engine's purpose is to process events while the main isolate is gone,
     * so keeping it alive after the main engine returns is both unnecessary
     * and a source of plugin-channel conflicts that can block the main
     * engine's boot (manifests as a stuck splash / logo, or as
     * MissingPluginException on the {@code /methods} channel, when an FGS
     * kept the process alive post-termination).
     */
    static synchronized void destroyBackgroundIsolate() {
        if (sBackgroundFlutterEngine != null) {
            Log.d(BackgroundFetch.TAG, "[HeadlessTask] destroying background isolate (main engine attaching)");
            sBackgroundFlutterEngine.destroy();
            sBackgroundFlutterEngine = null;
        }
        if (sDispatchChannel != null) {
            sDispatchChannel.setMethodCallHandler(null);
            sDispatchChannel = null;
        }
        sHeadlessTaskRegistered.set(false);
    }

    public HeadlessTask(Context context, BGTask task) {
        mContext = context;
        mTask = task;
        Log.d(BackgroundFetch.TAG, "\uD83D\uDC80 [HeadlessTask " + task.getTaskId() + "]");
        BackgroundFetch.getThreadPool().execute(new TaskRunner());
    }

    @Override
    public void onMethodCall(MethodCall call, @NonNull MethodChannel.Result result) {
        Log.i(BackgroundFetch.TAG,"$ " + call.method);
        if (call.method.equalsIgnoreCase(ACTION_INITIALIZED)) {
            initialize();
        } else {
            result.notImplemented();
        }
    }

    private void initialize() {
        // (WO-014) Flutter binds a message to its handler when it arrives and runs it later on the main looper, so an
        // "initialized" sent just before destroyBackgroundIsolate() still lands here after it.  Setting the flag for a
        // destroyed engine would leave it set with no engine or channel, and the next headless task would crash in
        // dispatch().  The task never reached Dart: finish it.
        if (mEngine == null || mEngine != sBackgroundFlutterEngine) {
            Log.w(BackgroundFetch.TAG, "[HeadlessTask] ignoring initialized from a destroyed background isolate: " + mTask.getTaskId());
            BackgroundFetch.getInstance(mContext).finish(mTask.getTaskId());
            return;
        }
        synchronized (sOnInitializedListeners) {
            if (!sOnInitializedListeners.isEmpty()) {
                for (OnInitializedCallback callback : sOnInitializedListeners) {
                    callback.onInitialized(sBackgroundFlutterEngine);
                }
                sOnInitializedListeners.clear();
            }
        }
        sHeadlessTaskRegistered.set(true);
        dispatch();
    }

    @Override
    public void run() {
        dispatch();
    }

    // Send event to Client.
    private void dispatch() {
        if (sBackgroundFlutterEngine == null) {
            // (WO-014) With no engine nothing is registered: a flag left set must not stop a fresh engine starting.
            sHeadlessTaskRegistered.set(false);
            startBackgroundIsolate();
            // (WO-014) No engine started: startBackgroundIsolate() has already finished this task.
            if (sBackgroundFlutterEngine == null) return;
        }

        if (!sHeadlessTaskRegistered.get()) {
            // Queue up events while background isolate is starting
            Log.d(BackgroundFetch.TAG, "[HeadlessTask] waiting for client to initialize");
            return;
        }

        // (WO-014) Read the channel once and never call a null one: this runs on the main looper, where nothing
        // catches the NullPointerException.
        MethodChannel dispatchChannel = sDispatchChannel;
        if (dispatchChannel == null) {
            Log.w(BackgroundFetch.TAG, "[HeadlessTask] no dispatch channel: " + mTask.getTaskId());
            BackgroundFetch.getInstance(mContext).finish(mTask.getTaskId());
            return;
        }

        JSONObject response = new JSONObject();
        try {
            response.put("callbackId", mClientCallbackId);
            response.put("task", mTask.toJson());
            dispatchChannel.invokeMethod("", response);
        } catch (JSONException e) {
            BackgroundFetch.getInstance(mContext).finish(mTask.getTaskId());
            Log.e(BackgroundFetch.TAG, e.getMessage());
            e.printStackTrace();
        }
    }

    private void startBackgroundIsolate() {
        if (sBackgroundFlutterEngine != null) {
            Log.w(BackgroundFetch.TAG, "Background isolate already started");
            return;
        }

        FlutterApplicationInfo info = ApplicationInfoLoader.load(mContext);
        String appBundlePath = info.flutterAssetsDir;

        AssetManager assets = mContext.getAssets();
        if (!sHeadlessTaskRegistered.get()) {
            sBackgroundFlutterEngine = new FlutterEngine(mContext);
            mEngine = sBackgroundFlutterEngine;  // (WO-014)
            DartExecutor executor = sBackgroundFlutterEngine.getDartExecutor();
            // Create the Transmitter channel
            sDispatchChannel = new MethodChannel(executor, METHOD_CHANNEL_NAME, JSONMethodCodec.INSTANCE);
            sDispatchChannel.setMethodCallHandler(this);

            // (WO-014) Only after the engine exists: in a cold process its constructor loads libflutter and the
            // callback cache this lookup reads.
            FlutterCallbackInformation callbackInfo = FlutterCallbackInformation.lookupCallbackInformation(mRegistrationCallbackId);

            if (callbackInfo == null) {
                Log.e(BackgroundFetch.TAG, "Fatal: failed to find callback: " + mRegistrationCallbackId);
                // (WO-014) Tear down the engine just created: it will never send "initialized", and left in place it
                // would hold every later task in "waiting for client to initialize".
                sDispatchChannel.setMethodCallHandler(null);
                sDispatchChannel = null;
                sBackgroundFlutterEngine.destroy();
                sBackgroundFlutterEngine = null;
                mEngine = null;
                BackgroundFetch.getInstance(mContext).finish(mTask.getTaskId());
                return;
            }
            DartExecutor.DartCallback dartCallback = new DartExecutor.DartCallback(assets, appBundlePath, callbackInfo);
            executor.executeDartCallback(dartCallback);
        }
    }

    /**
     * Persist callbacks in Background-thread.
     */
    static class RegistrationTask implements Runnable {
        private Context mContext;
        private List<Object> mCallbacks;

        RegistrationTask(Context context, List<Object>callbacks) {
            mContext = context;
            mCallbacks = callbacks;
        }

        @Override
        public void run() {
            SharedPreferences prefs = mContext.getSharedPreferences(BackgroundFetch.TAG, Context.MODE_PRIVATE);

            // There is weirdness with the class of these callbacks (Integer vs Long) between assembleDebug vs assembleRelease.
            Object cb1 = mCallbacks.get(0);
            Object cb2 = mCallbacks.get(1);

            SharedPreferences.Editor editor = prefs.edit();
            if (cb1.getClass() == Long.class) {
                editor.putLong(KEY_REGISTRATION_CALLBACK_ID, (Long) cb1);
            } else if (cb1.getClass() == Integer.class) {
                editor.putLong(KEY_REGISTRATION_CALLBACK_ID, ((Integer) cb1).longValue());
            }

            if (cb2.getClass() == Long.class) {
                editor.putLong(KEY_CLIENT_CALLBACK_ID, (Long) cb2);
            } else if (cb2.getClass() == Integer.class) {
                editor.putLong(KEY_CLIENT_CALLBACK_ID, ((Integer) cb2).longValue());
            }
            editor.apply();
        }
    }

    /**
     * Load from SharedPreferences in a background-thread then dispatch on the main-thread.
     */
    class TaskRunner implements Runnable {
        @Override
        public void run() {
            SharedPreferences prefs = mContext.getSharedPreferences(BackgroundFetch.TAG, Context.MODE_PRIVATE);
            mRegistrationCallbackId = prefs.getLong(KEY_REGISTRATION_CALLBACK_ID, -1);
            mClientCallbackId = prefs.getLong(KEY_CLIENT_CALLBACK_ID, -1);

            BackgroundFetch.getUiHandler().post(HeadlessTask.this);
        }
    }

    public static void onInitialized(OnInitializedCallback callback) {
        synchronized (sOnInitializedListeners) {
            sOnInitializedListeners.add(callback);
        }
    }

    public interface OnInitializedCallback {
        void onInitialized(FlutterEngine engine);
    }
}
