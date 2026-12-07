package io.velocache.proxy.model;

import ai.onnxruntime.OrtException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * Loads model versions from one fixed directory and puts them into use.
 *
 * A version is a sub-directory holding {@code admission.onnx} and {@code golden.csv}, as
 * written by {@code ml/train_admission.py}. A version is only ever named, never given as
 * a path, and a model goes into use only after it reproduces its reference scores.
 */
public final class ModelRegistry {

    /** Thrown when a version cannot be loaded; the message is safe to show to the caller. */
    public static final class ModelLoadException extends Exception {
        public ModelLoadException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** @param maxGoldenDifference largest gap between this runtime's scores and the recorded ones */
    public record Loaded(String version, double maxGoldenDifference) {}

    private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

    private final Path directory;
    private final double tolerance;
    private final ModelHolder holder;

    public ModelRegistry(Path directory, double tolerance, ModelHolder holder) {
        this.directory = directory.toAbsolutePath().normalize();
        this.tolerance = tolerance;
        this.holder = holder;
    }

    public ModelHolder holder() {
        return holder;
    }

    /** Loads, checks and swaps in a version. On any failure the model in use stays in use. */
    public synchronized Loaded load(String version) throws ModelLoadException {
        if (version == null || !VERSION.matcher(version).matches() || version.contains("..")) {
            throw new ModelLoadException("version must be a plain name (letters, digits, '.', '_', '-')", null);
        }
        Path dir = directory.resolve(version).normalize();
        if (!dir.getParent().equals(directory)) {
            throw new ModelLoadException("version must be a plain name", null);
        }
        Path onnx = dir.resolve("admission.onnx");
        Path golden = dir.resolve("golden.csv");
        if (!Files.isRegularFile(onnx) || !Files.isRegularFile(golden)) {
            throw new ModelLoadException("version '" + version + "' has no admission.onnx and golden.csv", null);
        }
        OnnxModel model;
        try {
            model = OnnxModel.load(version, onnx);
        } catch (OrtException e) {
            throw new ModelLoadException("version '" + version + "' is not a readable ONNX model", e);
        }
        double difference;
        try {
            difference = model.maxGoldenDifference(golden);
        } catch (IOException | OrtException | RuntimeException e) {
            model.close();
            throw new ModelLoadException("version '" + version + "' could not be checked against its reference scores", e);
        }
        if (difference > tolerance) {
            model.close();
            throw new ModelLoadException("version '" + version + "' differs from its reference scores by "
                    + difference + " (limit " + tolerance + ")", null);
        }
        holder.swap(model);
        return new Loaded(version, difference);
    }
}
