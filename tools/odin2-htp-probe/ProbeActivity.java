package cat.dcat.odin2.htpprobe;

import android.app.Activity;
import android.os.Bundle;
import android.os.Process;
import android.system.Os;
import android.util.Log;
import android.widget.ScrollView;
import android.widget.TextView;
import ai.onnxruntime.*;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

public final class ProbeActivity extends Activity {
    private static final String TAG = "OdinHtpProbe";
    private TextView output;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        ScrollView scroll = new ScrollView(this);
        output = new TextView(this);
        output.setTextIsSelectable(true);
        output.setPadding(32, 32, 32, 32);
        scroll.addView(output);
        setContentView(scroll);
        new Thread(() -> {
            try {
                runProbe();
            } catch (Exception | LinkageError failure) {
                Log.e(TAG, "Probe exception", failure);
                report("FAIL  " + failure);
            }
        }, "htp-probe").start();
    }

    private void report(String line) {
        Log.i(TAG, line);
        runOnUiThread(() -> output.append(line + "\n"));
    }

    private void runProbe() throws Exception {
        String domain = new String(Files.readAllBytes(Paths.get("/proc/self/attr/current"))).trim();
        report("UID " + Process.myUid() + "  " + domain);
        String lib = getApplicationInfo().nativeLibraryDir;
        String mode = getIntent().getStringExtra("mode");
        boolean cpuControl = "cpu-control".equals(mode);
        boolean autoArch = "auto-htp".equals(mode);
        String test = cpuControl ? "CPU control" : autoArch ? "QNN HTP auto" : "QNN HTP V73";
        report("Test: " + test);
        if (!cpuControl) {
            Os.setenv("ADSP_LIBRARY_PATH", lib + ";/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/dsp", true);
            System.loadLibrary("cdsprpc");
            System.loadLibrary("QnnHtpV73Stub");
            report("Loaded FastRPC and V73 stub");
        }

        OrtEnvironment env = OrtEnvironment.getEnvironment(OrtLoggingLevel.ORT_LOGGING_LEVEL_INFO, TAG);
        try (OrtSession.SessionOptions options = new OrtSession.SessionOptions();
             InputStream model = getAssets().open("add.onnx")) {
            options.setIntraOpNumThreads(1);
            options.setInterOpNumThreads(1);
            options.enableProfiling(new File(getCacheDir(), "ort").getPath());
            File timing = new File(getCacheDir(), "qnn.csv");
            if (!cpuControl) {
                options.addConfigEntry("session.disable_cpu_ep_fallback", "1");
                Map<String, String> qnn = new HashMap<>();
                qnn.put("backend_path", new File(lib, "libQnnHtp.so").getPath());
                if (!autoArch) qnn.put("htp_arch", "73");
                qnn.put("offload_graph_io_quantization", "0");
                qnn.put("profiling_level", "basic");
                qnn.put("profiling_file_path", timing.getPath());
                options.addQnn(qnn);
                report("Creating " + test + " session · CPU fallback disabled");
            }
            try (OrtSession session = env.createSession(model.readAllBytes(), options)) {
                report("Session created");
                checkSum(env, session, new int[]{1,2,4,8,16,32,64,128}, new int[]{3,6,9,12,15,18,21,24});
                checkSum(env, session, new int[]{255,200,0,7,90,1,13,44}, new int[]{2,90,11,13,100,42,0,27});
                JSONArray profile = new JSONArray(new String(Files.readAllBytes(Paths.get(session.endProfiling()))));
                int kernels = 0;
                String expectedProvider = cpuControl ? "CPUExecutionProvider" : "QNNExecutionProvider";
                for (int i = 0; i < profile.length(); i++) {
                    JSONObject event = profile.getJSONObject(i);
                    JSONObject args = event.optJSONObject("args");
                    if (!"Node".equals(event.optString("cat")) || args == null || !args.has("provider")) continue;
                    String provider = args.getString("provider");
                    report(event.optString("name") + "  " + provider);
                    if (!expectedProvider.equals(provider)) throw new IllegalStateException("Unexpected provider " + provider);
                    kernels++;
                }
                if (kernels < 2) throw new IllegalStateException("Missing per-run kernel events: " + kernels);
                if (!cpuControl && timing.isFile()) {
                    for (String line : Files.readAllLines(timing.toPath())) {
                        if (line.toLowerCase(java.util.Locale.ROOT).contains("accelerator")) report(line);
                    }
                }
                report("PASS  " + test + " · 2/2 outputs correct · " + kernels + " " + expectedProvider + " kernel events");
            }
        }
    }

    private static OnnxTensor input(OrtEnvironment env, int[] values) throws OrtException {
        ByteBuffer buffer = ByteBuffer.allocateDirect(values.length);
        for (int value : values) buffer.put((byte)value);
        buffer.flip();
        return OnnxTensor.createTensor(env, buffer, new long[]{1,1,1,values.length}, OnnxJavaType.UINT8);
    }

    private void checkSum(OrtEnvironment env, OrtSession session, int[] x, int[] y) throws OrtException {
        try (OnnxTensor a = input(env, x); OnnxTensor b = input(env, y);
             OrtSession.Result result = session.run(Map.of("x", a, "y", b))) {
            ByteBuffer raw = ((OnnxTensor) result.get(0)).getByteBuffer();
            if (raw.remaining() != x.length) throw new IllegalStateException("Unexpected output size");
            int[] got = new int[x.length];
            for (int i = 0; i < x.length; i++) {
                got[i] = Byte.toUnsignedInt(raw.get());
                if (got[i] != Math.min(255, x[i] + y[i])) throw new IllegalStateException("Wrong sum at " + i + ": " + got[i]);
            }
            report("Verified " + Arrays.toString(got));
        }
    }
}
