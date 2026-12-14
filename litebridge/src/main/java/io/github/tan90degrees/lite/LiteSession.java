package io.github.tan90degrees.lite;

import android.content.Context;
import com.google.ai.edge.litert.Accelerator;
import com.google.ai.edge.litert.CompiledModel;
import com.google.ai.edge.litert.Environment;
import com.google.ai.edge.litert.TensorBuffer;
import java.util.EnumMap;
import java.util.List;

/** Keep the LiteRT Kotlin ABI private and bind all native objects to one worker. */
public final class LiteSession implements AutoCloseable {
    private Environment env;
    private CompiledModel model;
    private List<TensorBuffer> inputs;
    private List<TensorBuffer> outputs;

    public LiteSession(Context context, String path, String target) throws Exception {
        boolean ready = false;
        try {
            Accelerator accelerator = Accelerator.valueOf(target);
            EnumMap<Environment.Option,String> dirs = new EnumMap<>(Environment.Option.class);
            if (accelerator == Accelerator.NPU) {
                String dir = context.getApplicationInfo().nativeLibraryDir;
                dirs.put(Environment.Option.CompilerPluginLibraryDir, dir);
                dirs.put(Environment.Option.DispatchLibraryDir, dir);
            }
            env = Environment.create(context, dirs);
            if (!env.getAvailableAccelerators().contains(accelerator))
                throw new IllegalStateException("驱动未提供 " + target + "，可用 " + env.getAvailableAccelerators());
            CompiledModel.Options options = new CompiledModel.Options(accelerator).disableAutoFallbackToCpu();
            model = path.startsWith("/") ? CompiledModel.create(path, options, env)
                    : CompiledModel.create(context.getAssets(), path, options, env);
            inputs = model.createInputBuffers();
            outputs = model.createOutputBuffers();
            if (inputs.size()!=1 || outputs.isEmpty()) throw new IllegalArgumentException("模型输入输出异常");
            ready = true;
        } finally {
            if (!ready) close();
        }
    }

    public float[][] run(float[] rgb) throws Exception {
        inputs.get(0).writeFloat(rgb);
        model.run(inputs, outputs);
        float[][] values = new float[outputs.size()][];
        for (int i=0; i<values.length; i++) values[i] = outputs.get(i).readFloat();
        return values;
    }

    private static void release(AutoCloseable x) {
        if (x != null) try { x.close(); } catch (Exception ignored) {}
    }

    @Override public void close() {
        if (outputs != null) for (TensorBuffer x : outputs) release(x);
        if (inputs != null) for (TensorBuffer x : inputs) release(x);
        release(model);
        release(env);
        inputs = null;
        outputs = null;
        model = null;
        env = null;
    }
}
