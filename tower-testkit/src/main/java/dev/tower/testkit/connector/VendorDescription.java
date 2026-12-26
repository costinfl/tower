package dev.tower.testkit.connector;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import com.atlassian.oai.validator.OpenApiInteractionValidator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.atlassian.oai.validator.model.Request;
import com.atlassian.oai.validator.model.SimpleResponse;
import com.atlassian.oai.validator.report.ValidationReport;

/**
 * The vendor's own description of their API, used to check our fixtures against
 * something we did not write (ADR-019).
 *
 * <p>The problem this exists for: a canned response written by hand and a
 * Connector written by hand carry the same beliefs about the vendor. If a field
 * name was guessed wrong, both are wrong the same way, and the test passes.
 * Implementation-Plan.md already put it as well as it can be put — "a test
 * written against our own Connector could only confirm what we already
 * intended". A vendor's published description is the cheapest opinion available
 * that is not ours.
 *
 * <p>What it does not establish: that the vendor's server answers the way the
 * vendor's description says. Descriptions drift from implementations. The live
 * checks in CHECKLIST.md are what settle that, and they stay outstanding however
 * green this is.
 *
 * <p>Absent by design rather than by accident. A description that could not be
 * vendored leaves {@link #at} empty and a test skipping with a stated reason,
 * which is honest. What it must never do is pass quietly.
 *
 * <p>Where the description is wrong about the vendor, the fixture is not bent to
 * agree with it. The contradiction is written down as an {@link Erratum} beside
 * the slice, waiving that one violation and nothing else.
 */
public final class VendorDescription {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Path slice;
    private final OpenApiInteractionValidator validator;
    private final List<Erratum> errata;
    private final Set<Erratum> exercised = new LinkedHashSet<>();

    private VendorDescription(Path slice, OpenApiInteractionValidator validator, List<Erratum> errata) {
        this.slice = slice;
        this.validator = validator;
        this.errata = errata;
    }

    /**
     * One place where the vendor's description contradicts the vendor.
     *
     * <p>Narrow on purpose: one operation, one status, one field, one kind of
     * violation. It waives exactly that and nothing else, so a fixture that is
     * wrong in some other way, or wrong in the same way in another field, still
     * fails. And it has to give a reason, because an erratum nobody can justify is
     * a fixture being excused rather than a description being corrected.
     *
     * @param operation the path as the description writes it
     * @param pointer   the JSON pointer of the field in the response body
     * @param key       the validator's message key, e.g. a format violation
     * @param reason    why the description is wrong here and the fixture is not
     */
    public record Erratum(String operation, int status, String pointer, String key, String reason) {

        boolean waives(String operation, int status, ValidationReport.Message message) {
            return this.operation.equals(operation)
                    && this.status == status
                    && this.key.equals(message.getKey())
                    && pointerOf(message).map(pointer::equals).orElse(false);
        }

        @Override
        public String toString() {
            return operation + " " + status + " at " + pointer + " (" + key + ")";
        }
    }

    /**
     * The description at this path, or empty when it is not committed.
     *
     * <p>Paths are resolved from the repository root, found by walking up from the
     * working directory, so a test reads the same file whether Maven ran it from
     * the reactor root or from inside the module.
     *
     * <p>Errata for {@code x.slice.json} are read from {@code x.errata.json} beside
     * it when that file exists. They live apart from the slice so the slice stays
     * byte-for-byte what {@code scripts/slice-openapi.py} produces, and
     * {@code scripts/check-openapi-drift.sh} keeps meaning what it says.
     */
    public static Optional<VendorDescription> at(String repositoryRelativePath) {
        Path slice = repositoryRoot().resolve(repositoryRelativePath);
        if (!Files.isRegularFile(slice)) {
            return Optional.empty();
        }
        String description = read(slice);
        return Optional.of(new VendorDescription(slice,
                OpenApiInteractionValidator.createFor(description).build(),
                errataFor(slice, description)));
    }

    /** The errata this description is read with, in the order the file lists them. */
    public List<Erratum> errata() {
        return errata;
    }

    /** Why a test that wanted this description is being skipped. */
    public static String absenceOf(String repositoryRelativePath) {
        return repositoryRelativePath + " is not committed, so these fixtures are checked"
                + " against nobody's description but our own. specs/README.md says how to"
                + " produce it and what to check before committing it.";
    }

    /**
     * Fails unless this body is what the vendor says that operation answers.
     *
     * @param pathTemplate the path as the description writes it, braces and all
     * @param status       the status the fixture stands for
     * @param body         the fixture, exactly as the fake server would serve it
     */
    public void requireResponseMatches(String pathTemplate, int status, String body) {
        ValidationReport report = validator.validateResponse(
                pathTemplate, Request.Method.GET,
                SimpleResponse.Builder.status(status)
                        .withContentType("application/json")
                        .withBody(body)
                        .build());

        List<ValidationReport.Message> unwaived = new ArrayList<>();
        for (ValidationReport.Message message : report.getMessages()) {
            if (message.getLevel() != ValidationReport.Level.ERROR) {
                continue;
            }
            Optional<Erratum> waiver = errata.stream()
                    .filter(erratum -> erratum.waives(pathTemplate, status, message))
                    .findFirst();
            waiver.ifPresentOrElse(exercised::add, () -> unwaived.add(message));
        }

        if (!unwaived.isEmpty()) {
            throw new AssertionError("This fixture is not what " + slice.getFileName()
                    + " says " + pathTemplate + " answers with " + status + ":\n"
                    + unwaived.stream()
                            .map(VendorDescription::describe)
                            .collect(Collectors.joining("\n"))
                    + "\n\nEither the fixture is wrong, or the vendor changed their description."
                    + " scripts/check-openapi-drift.sh tells the two apart.");
        }
    }

    /**
     * Fails unless every erratum has waived something since this description was
     * read.
     *
     * <p>The other half of keeping errata honest. A vendor who corrects their
     * description leaves the erratum waiving nothing, and an erratum that waives
     * nothing is a standing excuse waiting for a fixture to need it. A test that
     * serves every fixture calls this last, so the erratum is deleted the day it
     * stops being true rather than whenever somebody happens to notice.
     */
    public void requireEveryErratumExercised() {
        List<Erratum> idle = errata.stream().filter(erratum -> !exercised.contains(erratum)).toList();
        if (!idle.isEmpty()) {
            throw new AssertionError("These errata in " + errataPathOf(slice).getFileName()
                    + " waived nothing — the description no longer contradicts the fixture there,"
                    + " so the erratum should be deleted:\n"
                    + idle.stream().map(erratum -> "  - " + erratum).collect(Collectors.joining("\n")));
        }
    }

    /**
     * One violation, with the field it is about.
     *
     * <p>The library's own message is "string found, integer expected", which
     * against a six-kilobyte body is close to useless. The pointer that says
     * <em>which</em> field is in the message's context rather than its text, so it
     * is put back where a reader will look. The key is printed too, because it is
     * what an erratum has to name.
     */
    private static String describe(ValidationReport.Message message) {
        String where = pointerOf(message).map(pointer -> " at " + pointer).orElse("");
        return "  - " + message.getMessage() + where + " [" + message.getKey() + "]";
    }

    private static Optional<String> pointerOf(ValidationReport.Message message) {
        return message.getContext()
                .flatMap(ValidationReport.MessageContext::getPointers)
                .map(ValidationReport.MessageContext.Pointers::getInstance);
    }

    private static Path errataPathOf(Path slice) {
        String name = slice.getFileName().toString();
        String stem = name.endsWith(".slice.json")
                ? name.substring(0, name.length() - ".slice.json".length())
                : name.replaceFirst("\\.json$", "");
        return slice.resolveSibling(stem + ".errata.json");
    }

    /**
     * The errata beside this slice, refused loudly when malformed.
     *
     * <p>An erratum that names an operation the slice does not carry, or leaves out
     * its reason, is refused when it is read rather than left to waive nothing in
     * silence or waive something for no stated cause.
     */
    private static List<Erratum> errataFor(Path slice, String description) {
        Path file = errataPathOf(slice);
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            JsonNode paths = JSON.readTree(description).path("paths");
            List<Erratum> errata = new ArrayList<>();
            for (JsonNode entry : JSON.readTree(read(file)).path("errata")) {
                Erratum erratum = new Erratum(
                        required(file, entry, "operation"),
                        entry.path("status").asInt(0),
                        required(file, entry, "pointer"),
                        required(file, entry, "key"),
                        required(file, entry, "reason"));
                if (!paths.has(erratum.operation())) {
                    throw new IllegalStateException(file.getFileName() + " has an erratum for "
                            + erratum.operation() + ", which " + slice.getFileName() + " does not carry.");
                }
                if (erratum.status() == 0) {
                    throw new IllegalStateException(file.getFileName() + ": erratum " + erratum
                            + " names no status.");
                }
                errata.add(erratum);
            }
            return List.copyOf(errata);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + file, e);
        }
    }

    private static String required(Path file, JsonNode entry, String field) {
        String value = entry.path(field).asText("");
        if (value.isBlank()) {
            throw new IllegalStateException(file.getFileName() + ": an erratum has no " + field + ".");
        }
        return value;
    }

    private static String read(Path path) {
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + path, e);
        }
    }

    /**
     * The repository root.
     *
     * <p>Found by looking for the directory holding {@code specs}, rather than
     * assumed to be the working directory: Surefire runs with the module as its
     * working directory, and a relative path would resolve differently depending
     * on whether the whole reactor or one module was built.
     */
    private static Path repositoryRoot() {
        Path candidate = Path.of("").toAbsolutePath();
        while (candidate != null) {
            if (Files.isDirectory(candidate.resolve("specs"))) {
                return candidate;
            }
            candidate = candidate.getParent();
        }
        throw new IllegalStateException(
                "Could not find the repository root: no directory above "
                        + Path.of("").toAbsolutePath() + " holds specs/.");
    }
}
