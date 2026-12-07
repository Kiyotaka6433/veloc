package io.velocache.proxy.model;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.FloatBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;

/**
 * One trained admission model, loaded from an ONNX file. {@link #score} may be called
 * from any number of threads at once.
 *
 * Two shapes of model are understood, told apart by their outputs: a regressor with one
 * output (expected future requests) and a classifier with two (label, probabilities), for
 * which the score is the probability of the positive class.
 */
public final class OnnxModel implements AutoCloseable {

    private final String version;
    private final OrtEnvironment environment;
    private final OrtSession session;
    private final String inputName;
    private final int scoreOutput;

    private OnnxModel(String version, OrtEnvironment environment, OrtSession session) throws OrtException {
        this.version = version;
        this.environment = environment;
        this.session = session;
        this.inputName = session.getInputNames().iterator().next();
        this.scoreOutput = session.getNumOutputs() >= 2 ? 1 : 0;
    }

    public static OnnxModel load(String version, Path onnxFile) throws OrtException {
        OrtEnvironment environment = OrtEnvironment.getEnvironment();
        try (OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
            // One row per call: extra threads inside the runtime would only add hand-off cost.
            options.setIntraOpNumThreads(1);
            options.setInterOpNumThreads(1);
            return new OnnxModel(version, environment, environment.createSession(onnxFile.toString(), options));
        }
    }

    public String version() {
        return version;
    }

    /** @param features the inputs in the order of {@code AdmissionContext.toFeatures} */
    public float score(float[] features) throws OrtException {
        try (OnnxTensor input = OnnxTensor.createTensor(environment, FloatBuffer.wrap(features),
                        new long[] {1, features.length});
                OrtSession.Result result = session.run(Collections.singletonMap(inputName, input))) {
            Object value = result.get(scoreOutput).getValue();
            if (value instanceof float[][] rows) {
                return rows[0][rows[0].length - 1];
            }
            if (value instanceof float[] row) {
                return row[0];
            }
            throw new OrtException("unexpected model output type " + value.getClass().getSimpleName());
        }
    }

    /**
     * Scores the reference inputs written at training time and returns the largest
     * difference from the scores recorded with them. A model that passes this is the model
     * that was trained, read the way training read it.
     *
     * @param goldenCsv header row, then the features and the expected score per line
     */
    public double maxGoldenDifference(Path goldenCsv) throws IOException, OrtException {
        double worst = 0;
        int rows = 0;
        try (BufferedReader reader = Files.newBufferedReader(goldenCsv)) {
            reader.readLine();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                String[] cells = line.split(",");
                float[] features = new float[cells.length - 1];
                for (int i = 0; i < features.length; i++) {
                    features[i] = Float.parseFloat(cells[i]);
                }
                double expected = Double.parseDouble(cells[cells.length - 1]);
                worst = Math.max(worst, Math.abs(score(features) - expected));
                rows++;
            }
        }
        if (rows == 0) {
            throw new IOException("no reference rows in " + goldenCsv.getFileName());
        }
        return worst;
    }

    @Override
    public void close() {
        try {
            session.close();
        } catch (OrtException e) {
            throw new IllegalStateException("closing model " + version, e);
        }
    }
}
