package dev.talend.mcp;

import static dev.talend.mcp.McpActivator.modelRevision;
import static dev.talend.mcp.McpActivator.quote;
import static org.talend.commons.runtime.model.repository.ERepositoryStatus.DEFAULT;
import static org.talend.commons.runtime.model.repository.ERepositoryStatus.LOCK_BY_USER;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.InternalEObject;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.impl.ResourceSetImpl;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.talend.commons.runtime.model.emf.TalendXMIResource;
import org.talend.commons.runtime.model.repository.ERepositoryStatus;
import org.talend.core.context.RepositoryContext;
import org.talend.core.model.general.Project;
import org.talend.core.model.properties.PropertiesFactory;
import org.talend.core.model.properties.PropertiesPackage;
import org.talend.core.model.properties.Property;
import org.talend.core.model.repository.IRepositoryViewObject;
import org.talend.core.model.repository.LockInfo;
import org.talend.designer.core.model.utils.emf.talendfile.ConnectionType;
import org.talend.designer.core.model.utils.emf.talendfile.MetadataType;
import org.talend.designer.core.model.utils.emf.talendfile.NodeType;
import org.talend.designer.core.model.utils.emf.talendfile.ProcessType;
import org.talend.designer.core.model.utils.emf.talendfile.TalendFileFactory;
import org.talend.designer.core.model.utils.emf.talendfile.TalendFilePackage;
import org.talend.designer.joblet.model.JobletFactory;
import org.talend.designer.joblet.model.JobletProcess;
import org.talend.designer.mapper.model.emf.mapper.MapperData;
import org.talend.designer.mapper.model.emf.mapper.MapperFactory;
import org.talend.designer.mapper.model.emf.mapper.MapperTableEntry;
import org.talend.designer.mapper.model.emf.mapper.MapperPackage;
import org.talend.designer.mapreduce.mapRedProperties.MapRedPropertiesFactory;
import org.talend.designer.mapreduce.mapRedProperties.MapRedPropertiesPackage;
import org.talend.designer.mapreduce.mapRedProperties.MapReduceProcessItem;
import org.talend.repository.model.IProxyRepositoryFactory;

/** Synthetic native EMF/XMI resources, with an independent plan and repository behavior at the boundary. */
public final class SparkBatchSaveTest {
    private static final String PROJECT = "TEST_PROJECT";
    private static final String ID = "_synthetic_spark_batch";
    private static final String INSERT = """
        {"op":"insertSparkJava","from":"source_1","to":"sink_1","label":"row1","newFlow":"row2","column":7,"row":8}
        """;
    private static final String REPLACE = """
        {"op":"replaceSparkJoblet","node":"joblet_1"}
        """;
    private static final TalendFileFactory EMF = TalendFileFactory.eINSTANCE;
    private static final PropertiesFactory PROPS = PropertiesFactory.eINSTANCE;
    private static final List<String> JAVA_FLAGS = List.of("START", "SUBTREE_START", "END_OF_FLOW");

    private enum SaveFault {
        NONE, DETACH_PROPERTY, DETACH_DESIGN, DETACH_WRONG_STAMP, DETACH_WRONG_DISK, DETACH_WRONG_ID,
        DETACH_STAMP_DRIFT_ON_RELOAD, DETACH_STALE_RELOAD, DETACH_CHANGED_OLD_GRAPH, ATTACHED_CHANGED_GRAPH,
        RESOURCE_SET_PROPERTY_MISSING, RESOURCE_SET_DESIGN_MISSING, RESOURCE_SET_NATIVE_TRANSFER,
        RESOURCE_SET_TRANSFER_WRONG_URI, RESOURCE_SET_TRANSFER_WRONG_STAMP, RESOURCE_SET_TRANSFER_WRONG_GRAPH,
        RESOURCE_SET_NATIVE_SCREENSHOT_CHANGE, REBOUND_PROPERTY, REBOUND_DESIGN, URI_MISSING, URI_DRIFT
    }

    public static void main(String[] args) throws Exception {
        var root = Path.of(args[0]);
        if (args.length == 2 && "--split-only".equals(args[1])) {
            splitLookupRecovery(root);
            return;
        }
        refuses(() -> EditJobGraph.parse(payload(INSERT + "," + REPLACE, null)), "one at a time");
        refuses(() -> EditJobGraph.parse(payload(INSERT + ",{\"op\":\"moveNode\"}", null)), "one at a time");
        var binary = initial(false);
        var binaryCopy = SparkBatchSave.copy(binary);
        equal(SparkBatchSave.sameDesign(binary, binaryCopy), true);
        binaryCopy.getScreenshot()[0]++;
        equal(binary.getScreenshot()[0], (byte) 7);
        equal(SparkBatchSave.sameDesign(binary, binaryCopy), false);
        success(new Fixture(root.resolve("local"), false, false));
        success(new Fixture(root.resolve("remote"), true, true));
        detachRecovery(root.resolve("detach-recovery"));
        resourceSetRecovery(root.resolve("resource-set-recovery"));
        splitLookupRecovery(root.resolve("split-lookup"));

        var stale = new Fixture(root.resolve("stale"), false, false);
        stale.replacePersistedX(99);
        equal(stale.preview().get("error"), "persisted Spark Batch design does not match the expected graph");
        equal(stale.effects, List.of());

        var open = new Fixture(root.resolve("editor"), false, false);
        open.editorOpen = true;
        equal(open.preview().get("error"), "Spark Batch editor is open; close it first");
        equal(open.effects, List.of());

        var refusal = new Fixture(root.resolve("lock-refused"), true, false);
        String pin = refusal.pin();
        refusal.lockRefused = true;
        var failed = refusal.apply(pin);
        equal(failed.get("applied"), false);
        equal(failed.containsKey("lockRelease"), false);
        equal(refusal.effects, List.of("lock"));

        var uncertain = new Fixture(root.resolve("remote-lock-throws"), true, false);
        pin = uncertain.pin();
        uncertain.throwDuringLock = true;
        failed = uncertain.apply(pin);
        equal(failed.get("applied"), false);
        equal(failed.get("lockRelease"), "unverified");
        equal(failed.get("error"), "IllegalStateException");
        equal(uncertain.effects, List.of("lock"));

        var unavailable = new Fixture(root.resolve("not-free"), true, false);
        unavailable.freeStatus = ERepositoryStatus.WARN;
        equal(unavailable.preview().get("ok"), false);
        equal(unavailable.effects, List.of());

        var drift = new Fixture(root.resolve("drift"), true, false);
        pin = drift.pin();
        drift.driftBeforeSave = true;
        failed = drift.apply(pin);
        equal(failed.get("stage"), "preSave");
        equal(failed.get("applied"), false);
        equal(failed.get("lockRelease"), "verified");
        equal(drift.effects, List.of("lock", "reload", "unlock", "reload"));
        equal(nodeId(drift.lockedOriginal.getProcess().getNode().getLast()), "sink_1");
        equal(drift.readPersisted().getNode().size(), 2);
        equal(((NodeType) drift.readPersisted().getNode().getFirst()).getPosX(), 99);

        var ambiguous = new Fixture(root.resolve("save-throws"), true, false);
        pin = ambiguous.pin();
        ambiguous.throwAfterSave = true;
        failed = ambiguous.apply(pin);
        equal(failed.get("stage"), "save");
        equal(failed.get("applied"), "unknown");
        equal(failed.get("lockRelease"), "verified");
        equal(ambiguous.effects, List.of("lock", "save", "reload", "unlock", "reload"));
        equal(ambiguous.readPersisted().getNode().size(), 3);
        ambiguous.checkBackup(failed);

        var noSave = new Fixture(root.resolve("save-throws-before-write"), true, false);
        pin = noSave.pin();
        noSave.throwBeforeSave = true;
        failed = noSave.apply(pin);
        equal(failed.get("stage"), "save");
        equal(failed.get("applied"), "unknown");
        equal(failed.get("lockRelease"), "verified");
        equal(noSave.effects, List.of("lock", "save", "reload", "unlock", "reload"));
        equal(modelRevision(noSave.item()), pin);
        equal(noSave.readPersisted().getNode().size(), 2);
        noSave.checkBackup(failed);

        var corrupted = new Fixture(root.resolve("corrupted"), true, false);
        pin = corrupted.pin();
        corrupted.corruptLayout = true;
        failed = corrupted.apply(pin);
        equal(failed.get("stage"), "verifyPersisted");
        equal(failed.get("applied"), "unknown");
        equal(corrupted.effects, List.of("lock", "save", "reload", "unlock", "reload"));
        equal(((NodeType) corrupted.readPersisted().getNode().getFirst()).getPosX(), 99);
        corrupted.checkBackup(failed);

        var changedBinary = new Fixture(root.resolve("changed-binary"), true, false);
        pin = changedBinary.pin();
        changedBinary.corruptScreenshot = true;
        failed = changedBinary.apply(pin);
        equal(failed.get("stage"), "verifyPersisted");
        equal(failed.get("applied"), "unknown");
        equal(changedBinary.effects, List.of("lock", "save", "reload", "unlock", "reload"));
        changedBinary.checkBackup(failed);

        var staleView = new Fixture(root.resolve("stale-repository-view"), true, false);
        pin = staleView.pin();
        staleView.staleViewAfterReload = true;
        failed = staleView.apply(pin);
        equal(failed.get("applied"), "unknown");
        equal(failed.get("lockRelease"), "unverified");
        equal(staleView.effects, List.of("lock", "save", "reload"));
        equal(staleView.readPersisted().getNode().size(), 3);
        staleView.checkBackup(failed);

        var noUnlock = new Fixture(root.resolve("no-unlock"), true, false);
        pin = noUnlock.pin();
        noUnlock.ignoreUnlock = true;
        failed = noUnlock.apply(pin);
        equal(failed.get("stage"), "releaseLock");
        equal(failed.get("applied"), "unknown");
        equal(failed.get("lockRelease"), "unverified");
        equal(noUnlock.effects, List.of("lock", "save", "reload", "unlock", "reload"));

        var warningAfterUnlock = new Fixture(root.resolve("unverified-release"), true, false);
        pin = warningAfterUnlock.pin();
        warningAfterUnlock.unexpectedReleaseStatus = true;
        failed = warningAfterUnlock.apply(pin);
        equal(failed.get("applied"), "unknown");
        equal(failed.get("lockRelease"), "unverified");
        equal(warningAfterUnlock.effects, List.of("lock", "save", "reload", "unlock", "reload"));

        var unsafeMode = new Fixture(root.resolve("unsafe-backup-mode"), false, false);
        Files.setPosixFilePermissions(unsafeMode.backupRoot, PosixFilePermissions.fromString("rwxrwxrwx"));
        backupRefused(unsafeMode);
        var unsafeLink = new Fixture(root.resolve("unsafe-backup-link"), false, false);
        var target = Files.move(unsafeLink.backupRoot, unsafeLink.backupRoot.resolveSibling("elsewhere"));
        Files.createSymbolicLink(unsafeLink.backupRoot, target);
        backupRefused(unsafeLink);
        try (var files = Files.list(target)) { equal(files.count(), 0L); }

        var driftAfterBackup = new Fixture(root.resolve("drift-after-backup"), false, false);
        pin = driftAfterBackup.pin();
        driftAfterBackup.driftAfterBackup = true;
        failed = driftAfterBackup.apply(pin);
        equal(failed.get("stage"), "preSave");
        equal(failed.get("applied"), false);
        equal(driftAfterBackup.effects, List.of("lock", "reload", "unlock", "reload"));
        equal(((NodeType) driftAfterBackup.readPersisted().getNode().getFirst()).getPosX(), 99);
        driftAfterBackup.checkBackup(failed);
        System.out.println("PASS: Spark Batch native EMF delta, local/remote locks, verified private backup, fresh readback, failure without re-save");
        if (args.length > 1) plannerIntegration(root.resolve("planner"), Path.of(args[1]));
    }

    private static void detachRecovery(Path root) throws Exception {
        for (SaveFault fault : SaveFault.values()) {
            if (!fault.name().startsWith("DETACH_") && fault != SaveFault.ATTACHED_CHANGED_GRAPH) continue;
            var fixture = new Fixture(root.resolve(fault.name()), true, false);
            String pin = fixture.pin();
            fixture.saveFault = fault;
            var receipt = fixture.apply(pin);
            boolean acceptedDetach = fault == SaveFault.DETACH_PROPERTY || fault == SaveFault.DETACH_DESIGN;
            boolean attachedMismatch = fault == SaveFault.ATTACHED_CHANGED_GRAPH;
            boolean reloadFailed = fault == SaveFault.DETACH_STAMP_DRIFT_ON_RELOAD || fault == SaveFault.DETACH_STALE_RELOAD;
            equal(receipt.get("ok"), acceptedDetach);
            equal(receipt.get("applied"), acceptedDetach ? true : "unknown");
            equal(receipt.get("stage"), acceptedDetach ? null : attachedMismatch ? "verifyLive"
                : reloadFailed ? "verifyDetachedRepository" : "verifyDetached");
            equal(receipt.get("lockRelease"), acceptedDetach || attachedMismatch ? "verified" : "unverified");
            equal(fixture.effects, acceptedDetach || attachedMismatch ? List.of("lock", "save", "reload", "unlock", "reload")
                : reloadFailed ? List.of("lock", "save", "reload") : List.of("lock", "save"));
            equal(fixture.readPersisted().getNode().size(), 3);
            fixture.checkBackup(receipt);
            if (acceptedDetach) {
                equal(fixture.item() != fixture.lockedOriginal, true);
                equal(receipt.get("revision"), modelRevision(fixture.item()));
                equal(fixture.factory.getStatus(fixture.item()), DEFAULT);
                equal(SparkBatchSave.sameDesign(fixture.item().getProcess(), fixture.readPersisted()), true);
            } else {
                equal(receipt.containsKey("revision"), false);
                equal(receipt.toString().contains(fixture.designPath.toString()), false);
                if (!attachedMismatch) equal(fixture.factory.getStatus(fixture.item()), LOCK_BY_USER);
            }
        }
        System.out.println("PASS: verified property/design detach; no unlock for changed stamp, graph, identity, or stale reload");
    }

    private static void splitLookupRecovery(Path root) throws Exception {
        for (String mode : List.of("same", "distinct", "stamp", "identity", "graph", "disk",
                "repeated", "stale", "alias", "reload-graph", "reload-stamp", "same-stamp-loss",
                "no-native-transfer", "original-drift", "unlock-throws", "lookup-unloads-fresh")) {
            var fixture = new Fixture(root.resolve(mode), true, false);
            fixture.saveFault = mode.equals("no-native-transfer") ? SaveFault.DETACH_PROPERTY : SaveFault.RESOURCE_SET_NATIVE_TRANSFER;
            fixture.splitLookup = mode;
            var result = fixture.apply(fixture.pin());
            boolean ok = List.of("same", "distinct", "lookup-unloads-fresh").contains(mode);
            boolean unlockThrows = mode.equals("unlock-throws");
            boolean reload = ok || unlockThrows || List.of("repeated", "stale", "alias", "reload-graph", "reload-stamp", "same-stamp-loss").contains(mode);
            equal(result.get("ok"), ok);
            equal(result.get("applied"), ok ? true : "unknown");
            equal(result.get("stage"), ok ? null : unlockThrows ? "releaseLock" : "verifyDetached");
            equal(result.get("lockRelease"), ok ? "verified" : "unverified");
            equal(result.get("lookupObject"), mode.startsWith("same") ? "same" : "distinct");
            equal(result.get("attachmentReason"), mode.equals("no-native-transfer") ? "properties-resource-missing" : "resource-set-mismatch");
            equal(result.get("substage"), switch (mode) {
                case "same", "distinct", "unlock-throws", "lookup-unloads-fresh" -> "release-verify";
                case "identity", "no-native-transfer" -> "resolve-visible";
                case "original-drift" -> "original-handles";
                case "stamp" -> "acquired-stamp";
                case "graph" -> "expected-live-graph";
                case "disk" -> "independent-disk";
                default -> "reload-verify";
            });
            equal(fixture.effects, ok ? List.of("lock", "save", "reload", "unlock", "reload")
                : unlockThrows ? List.of("lock", "save", "reload", "unlock")
                : reload ? List.of("lock", "save", "reload") : List.of("lock", "save"));
            if (mode.equals("no-native-transfer")) equal(result.get("error"), "resource-set-mismatch");
            if (mode.equals("original-drift")) equal(result.get("error"), "live Spark Batch graph changed during detachment");
            if (unlockThrows) {
                equal(Json.map(result.get("lockReleaseFailure")).get("reason"), "IllegalStateException");
                equal(fixture.factory.getStatus(fixture.item()), LOCK_BY_USER);
            }
            equal(fixture.unloadedFreshOnLookup, mode.equals("lookup-unloads-fresh"));
            equal(fixture.unloadedSplitResources, reload && !List.of("stale", "alias").contains(mode));
            equal(fixture.readPersisted().getNode().size(), 3);
            fixture.checkBackup(result);
        }
        System.out.println("PASS: same/distinct repeated split lookup and bounded reload refusal matrix");
    }

    private static void resourceSetRecovery(Path root) throws Exception {
        for (SaveFault fault : SaveFault.values()) {
            if (!(fault.name().startsWith("RESOURCE_SET_") || fault.name().startsWith("REBOUND_") || fault.name().startsWith("URI_"))) continue;
            var fixture = new Fixture(root.resolve(fault.name()), true, false);
            fixture.saveFault = fault;
            var receipt = fixture.apply(fixture.pin());
            boolean accepted = fault == SaveFault.RESOURCE_SET_PROPERTY_MISSING || fault == SaveFault.RESOURCE_SET_DESIGN_MISSING
                || fault == SaveFault.RESOURCE_SET_NATIVE_TRANSFER;
            String attachment = switch (fault) {
                case RESOURCE_SET_PROPERTY_MISSING -> "properties-resource-set-missing";
                case RESOURCE_SET_DESIGN_MISSING -> "design-resource-set-missing";
                case REBOUND_PROPERTY, REBOUND_DESIGN, URI_MISSING, URI_DRIFT -> null;
                default -> "resource-set-mismatch";
            };
            equal(receipt.get("attachmentReason"), attachment);
            equal(receipt.get("ok"), accepted);
            equal(receipt.get("applied"), accepted ? true : "unknown");
            equal(receipt.get("stage"), accepted ? null : attachment == null ? "verifyLive" : "verifyDetached");
            equal(receipt.get("lockRelease"), accepted ? "verified" : "unverified");
            equal(fixture.effects, accepted ? List.of("lock", "save", "reload", "unlock", "reload") : List.of("lock", "save"));
            equal(fixture.readPersisted().getNode().size(), 3);
            if (accepted) {
                equal(SparkBatchSave.sameDesign(fixture.item().getProcess(), fixture.readPersisted()), true);
                equal(receipt.get("revision"), modelRevision(fixture.item()));
            } else {
                String error = switch (fault) {
                    case REBOUND_PROPERTY -> "properties-resource-missing";
                    case REBOUND_DESIGN -> "design-resource-missing";
                    case URI_MISSING -> "design-uri-missing";
                    case URI_DRIFT -> "design-uri-changed";
                    case RESOURCE_SET_TRANSFER_WRONG_URI -> "post-save-detached-design-attachment-changed";
                    case RESOURCE_SET_TRANSFER_WRONG_STAMP -> "original Spark Batch lock could not be proven on the fresh target";
                    case RESOURCE_SET_TRANSFER_WRONG_GRAPH -> "fresh detached Spark Batch graph does not match the plan";
                    case RESOURCE_SET_NATIVE_SCREENSHOT_CHANGE -> "live Spark Batch graph changed during detachment";
                    default -> throw new AssertionError(fault);
                };
                equal(receipt.get("error"), error);
                equal(receipt.toString().contains(fixture.designPath.toString()), false);
            }
            fixture.checkBackup(receipt);
        }
        System.out.println("PASS: missing/split ResourceSet recovered only with stable handles, URI, graph and original stamp; drift/screenshot refuse");
    }

    private static void backupRefused(Fixture fixture) throws Exception {
        var refused = fixture.apply(fixture.pin());
        equal(refused.get("ok"), false);
        equal(refused.get("applied"), false);
        equal(refused.get("stage"), "backup");
        equal(refused.containsKey("backupId"), false);
        equal(fixture.effects, List.of("lock", "reload", "unlock", "reload"));
        try (var files = Files.list(fixture.backupRoot)) { equal(files.count(), 0L); }
    }

    private static void plannerIntegration(Path root, Path artifacts) throws Exception {
        SparkBatchSave.Planner nativePlan = (process, request) -> SparkBatchGraph.plan(process, request,
            SparkBatchSaveTest::javaTemplate, ignored -> jobletDefinition());
        for (String name : List.of("insert", "insert-flow", "replace", "replace-physical-upstream", "replace-tmap", "normalize")) {
            var before = readGraph(artifacts.resolve(name + "-before.item"));
            var expected = readGraph(artifacts.resolve(name + "-after.item"));
            var expectedDiff = Json.map(Json.parse(Files.readString(artifacts.resolve(name + "-diff.json"))));
            boolean noAppend = name.startsWith("replace") || name.equals("normalize");
            var fixture = new Fixture(root.resolve(name), true, noAppend, before);
            String request = Files.readString(artifacts.resolve(name + "-request.json")).strip()
                .replace("\"project\":\"TEST\"", "\"project\":\"" + PROJECT + "\"")
                .replace("\"item\":\"_spark\"", "\"item\":\"" + ID + "\"");
            var preview = fixture.run(request, nativePlan);
            equal(preview.get("ok"), true);
            equal(preview.get("changes"), List.of(expectedDiff));
            equal(preview.containsKey("backupId"), false);
            equal(fixture.effects, List.of());
            equal(SparkBatchSave.sameDesign(before, fixture.readPersisted()), true);
            var applied = fixture.run(confirm(request, (String) preview.get("revision")), nativePlan);
            equal(applied.get("ok"), true);
            equal(applied.get("applied"), true);
            equal(applied.get("type"), "MapReduceProcessItemImpl");
            equal(applied.get("previousRevision"), preview.get("revision"));
            equal(applied.get("revision"), modelRevision(fixture.item()));
            equal(applied.get("changes"), List.of(expectedDiff));
            equal(SparkBatchSave.sameDesign(expected, fixture.readPersisted()), true);
            equal(SparkBatchSave.sameDesign(expected, fixture.item().getProcess()), true);
            equal(fixture.effects, List.of("lock", "save", "reload", "unlock", "reload"));
            fixture.checkBackup(applied);
            checkIntermediateFlags(fixture.readPersisted(), expectedDiff.get("node"));
            checkIntermediateFlags(fixture.item().getProcess(), expectedDiff.get("node"));
            if (name.equals("normalize")) {
                var onlyFlags = SparkBatchSave.copy(before);
                var java = node(onlyFlags, expectedDiff.get("node"));
                for (String flag : JAVA_FLAGS) {
                    var parameter = EditJobGraph.parameter(java.getElementParameter(), flag);
                    equal(List.of(parameter.getField(), parameter.getValue()), List.of("CHECK", "true"));
                    parameter.setValue("false");
                }
                equal(SparkBatchSave.sameDesign(onlyFlags, fixture.readPersisted()), true);
            }
            var corrupted = new Fixture(root.resolve(name + "-bad-flag"), true, noAppend, before);
            corrupted.corruptJavaFlag = (String) expectedDiff.get("node");
            corrupted.flagToCorrupt = switch (name) {
                case "insert-flow", "replace-tmap" -> "SUBTREE_START";
                case "replace", "normalize" -> "END_OF_FLOW";
                default -> "START";
            };
            var bad = corrupted.run(confirm(request, modelRevision(corrupted.item())), nativePlan);
            equal(bad.get("ok"), false);
            equal(bad.get("applied"), "unknown");
            equal(bad.get("stage"), "verifyPersisted");
            equal(corrupted.effects, List.of("lock", "save", "reload", "unlock", "reload"));
            equal(EditJobGraph.parameter(node(corrupted.readPersisted(), corrupted.corruptJavaFlag)
                .getElementParameter(), corrupted.flagToCorrupt).getValue(), "true");
            corrupted.checkBackup(bad);
            if (name.equals("replace-tmap")) {
                assertTMapReplacement(before, fixture.readPersisted(), expectedDiff);
                assertTMapReplacement(before, fixture.item().getProcess(), expectedDiff);
                tMapFailures(root, request, before, expectedDiff, nativePlan);
            }
        }
        System.out.println("PASS: insert/replace/normalize CHECK flags on disk and reload; all six persisted flag corruptions refused");
        codeUpdates(root.resolve("code"), artifacts, nativePlan);
    }

    private static void codeUpdates(Path root, Path artifacts, SparkBatchSave.Planner nativePlan) throws Exception {
        var vendorBefore = readGraph(artifacts.resolve("code-before.item"));
        var vendorExpected = readGraph(artifacts.resolve("code-after.item"));
        var vendorDiff = Json.parse(Files.readString(artifacts.resolve("code-diff.json")));
        String vendorRequest = Files.readString(artifacts.resolve("code-request.json")).strip()
            .replace("\"project\":\"TEST\"", "\"project\":\"" + PROJECT + "\"")
            .replace("\"item\":\"_spark\"", "\"item\":\"" + ID + "\"");
        var vendor = new Fixture(root.resolve("two"), true, true, vendorBefore);
        var proposed = vendor.run(vendorRequest, nativePlan);
        equal(proposed.get("ok"), true);
        equal(proposed.get("changes"), List.of(vendorDiff));
        equal(vendor.effects, List.of());
        var saved = vendor.run(confirm(vendorRequest, (String) proposed.get("revision")), nativePlan);
        equal(saved.get("ok"), true);
        equal(saved.get("changes"), proposed.get("changes"));
        equal(SparkBatchSave.sameDesign(vendorExpected, vendor.readPersisted()), true);
        equal(SparkBatchSave.sameDesign(vendorExpected, vendor.item().getProcess()), true);
        equal(vendor.effects, List.of("lock", "save", "reload", "unlock", "reload"));
        vendor.checkBackup(saved);

        var fixture = new Fixture(root.resolve("seven"), true, true, javaJobs(7));
        var desired = new java.util.LinkedHashMap<String, String>();
        String fragment = "// synthetic CODE marker for one-save batch\n";
        for (int i = 1; i <= 7; i++) desired.put("tJava_" + i, fragment.repeat(185) + "// node " + i);
        String request = codeRequest(desired, "0.1");
        equal(request.getBytes(StandardCharsets.UTF_8).length >= 54 * 1024, true);
        equal(request.getBytes(StandardCharsets.UTF_8).length < 128 * 1024, true);
        var before = fixture.readPersisted();
        var preview = fixture.run(request, nativePlan);
        equal(preview.get("ok"), true);
        var diff = Json.map(Json.list(preview.get("changes")).getFirst());
        equal(diff.get("op"), "setSparkJavaCode");
        var updates = Json.list(diff.get("updates"));
        equal(updates.size(), 7);
        for (Object value : updates) {
            var change = Json.map(value);
            String id = (String) change.get("node");
            equal(change.get("beforeSha256"), sha(code(node(before, id))));
            equal(change.get("afterSha256"), sha(desired.get(id)));
        }
        equal(preview.toString().contains(fragment.strip()), false);
        equal(fixture.effects, List.of());
        var wrongVersion = fixture.run(codeRequest(desired, "0.2"), nativePlan);
        equal(wrongVersion.get("error"), "spark-batch-version-mismatch");
        equal(fixture.effects, List.of());
        var stale = fixture.run(confirm(request, "0".repeat(64)), nativePlan);
        equal(stale.get("applied"), false);
        equal(fixture.effects, List.of());
        fixture.saveFault = SaveFault.RESOURCE_SET_NATIVE_TRANSFER;
        var applied = fixture.run(confirm(request, (String) preview.get("revision")), nativePlan);
        equal(applied.get("ok"), true);
        equal(applied.get("changes"), preview.get("changes"));
        equal(applied.toString().contains(fragment.strip()), false);
        equal(fixture.effects, List.of("lock", "save", "reload", "unlock", "reload"));
        fixture.checkBackup(applied);
        var expected = SparkBatchSave.copy(before);
        desired.forEach((id, text) -> EditJobGraph.parameter(node(expected, id).getElementParameter(), "CODE").setValue(text));
        equal(SparkBatchSave.sameDesign(expected, fixture.readPersisted()), true);
        equal(SparkBatchSave.sameDesign(expected, fixture.item().getProcess()), true);
        for (String mode : List.of("same", "distinct")) {
            var split = new Fixture(root.resolve("seven-split-" + mode), true, true, before);
            split.saveFault = SaveFault.RESOURCE_SET_NATIVE_TRANSFER;
            split.splitLookup = mode;
            String splitPin = modelRevision(split.item());
            var result = split.run(confirm(request, splitPin), nativePlan);
            equal(result.get("ok"), true);
            equal(result.get("applied"), true);
            equal(result.get("lockRelease"), "verified");
            equal(result.get("previousRevision"), splitPin);
            equal(result.get("revision"), modelRevision(split.item()));
            equal(result.get("revision").equals(splitPin), false);
            equal(result.toString().contains(fragment.strip()), false);
            equal(result.get("substage"), "release-verify");
            equal(result.get("lookupObject"), mode);
            equal(result.get("changes"), preview.get("changes"));
            equal(split.effects, List.of("lock", "save", "reload", "unlock", "reload"));
            equal(SparkBatchSave.sameDesign(expected, split.readPersisted()), true);
            equal(SparkBatchSave.sameDesign(expected, split.item().getProcess()), true);
            split.checkBackup(result);
        }
        var mismatch = new Fixture(root.resolve("plan-moved-node"), true, true, before);
        var badPlan = mismatch.run(confirm(request, modelRevision(mismatch.item())), (process, op) -> {
            var real = nativePlan.plan(process, op);
            node(real.expected(), "tJava_1").setPosX(999);
            return real;
        });
        equal(badPlan.get("applied"), false);
        equal(badPlan.get("stage"), "mutate");
        equal(mismatch.effects, List.of("lock", "reload", "unlock", "reload"));
        equal(SparkBatchSave.sameDesign(before, mismatch.readPersisted()), true);
        equal(SparkBatchSave.sameDesign(before, mismatch.item().getProcess()), true);

        var competing = new Fixture(root.resolve("competing-lock"), true, true, before);
        competing.lockRefused = true;
        var refused = competing.run(confirm(request, modelRevision(competing.item())), nativePlan);
        equal(refused.get("applied"), false);
        equal(refused.containsKey("lockRelease"), false);
        equal(competing.effects, List.of("lock"));
        equal(SparkBatchSave.sameDesign(before, competing.readPersisted()), true);

        var corruption = new Fixture(root.resolve("corrupted"), true, true, before);
        corruption.corruptCodeNode = "tJava_7";
        var bad = corruption.run(confirm(request, modelRevision(corruption.item())), nativePlan);
        equal(bad.get("ok"), false);
        equal(bad.get("applied"), "unknown");
        equal(bad.get("stage"), "verifyPersisted");
        equal(bad.get("lockRelease"), "verified");
        equal(bad.containsKey("revision"), false);
        equal(bad.toString().contains(fragment.strip()), false);
        equal(corruption.effects, List.of("lock", "save", "reload", "unlock", "reload"));
        equal(code(node(corruption.readPersisted(), "tJava_7")), "// synthetic undesired write");
        corruption.checkBackup(bad);
        System.out.println("PASS: seven CODE updates >54KiB, hashed receipts, one save through attached/reloaded graph, fail-closed guards");
    }

    private static ProcessType javaJobs(int n) {
        var graph = initial(false);
        for (int i = 1; i <= n; i++) {
            var java = javaTemplate("tJava_" + i, 20 * i, 50);
            graph.getNode().add(java);
        }
        return graph;
    }

    private static String codeRequest(Map<String, String> desired, String version) {
        return payload("{\"op\":\"setSparkJavaCode\",\"expectedVersion\":" + quote(version) + ",\"updates\":["
            + String.join(",", desired.entrySet().stream().map(entry -> "{\"node\":" + quote(entry.getKey())
                + ",\"code\":" + quote(entry.getValue()) + "}").toList()) + "]}", null);
    }

    private static String code(NodeType node) {
        return EditJobGraph.parameter(node.getElementParameter(), "CODE").getValue();
    }

    private static String sha(String text) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    private static void checkIntermediateFlags(ProcessType graph, Object name) {
        NodeType java = node(graph, name);
        for (String flag : JAVA_FLAGS) {
            int count = 0;
            for (Object value : java.getElementParameter()) {
                var p = (org.talend.designer.core.model.utils.emf.talendfile.ElementParameterType) value;
                if (!flag.equals(p.getName())) continue;
                count++;
                equal(List.of(p.getField(), p.getValue()), List.of("CHECK", "false"));
            }
            equal(count, 1);
        }
    }

    private static String confirm(String request, String revision) {
        return request.substring(0, request.length() - 1)
            + ",\"dryRun\":false,\"confirm\":true,\"expectedRevision\":" + quote(revision) + "}";
    }

    private static NodeType node(ProcessType process, Object id) {
        for (Object value : process.getNode()) if (nodeId(value).equals(id)) return (NodeType) value;
        throw new AssertionError("node not found: " + id);
    }

    private static ConnectionType flow(ProcessType process, Object label) {
        for (Object value : process.getConnection()) {
            var edge = (ConnectionType) value;
            if (label.equals(edge.getLabel())) return edge;
        }
        throw new AssertionError("row edge not found: " + label);
    }

    private static MetadataType table(NodeType node, String connector) {
        for (Object value : node.getMetadata()) {
            var table = (MetadataType) value;
            if (connector.equals(table.getConnector())) return table;
        }
        throw new AssertionError("metadata connector not found: " + connector);
    }

    private static MapperData mapper(NodeType node) {
        equal(node.getComponentName(), "tMap");
        return (MapperData) node.getNodeData();
    }

    private static List<String> mapExpressions(MapperData mapper) {
        return mapper.getOutputTables().stream().flatMap(table -> table.getMapperTableEntries().stream())
            .map(MapperTableEntry::getExpression).toList();
    }

    private static void assertTMapReplacement(ProcessType before, ProcessType after, Map<String, Object> diff) {
        String old = flow(before, diff.get("inputLabel")).getTarget();
        NodeType replaced = node(before, old);
        NodeType java = node(after, diff.get("node"));
        equal(after.getNode().stream().anyMatch(value -> old.equals(nodeId(value))), false);
        equal(List.of(java.getPosX(), java.getPosY(), java.getOffsetLabelX(), java.getOffsetLabelY()),
            List.of(replaced.getPosX(), replaced.getPosY(), replaced.getOffsetLabelX(), replaced.getOffsetLabelY()));
        equal(List.of(java.getPosX(), java.getPosY(), java.getOffsetLabelX()), List.of(222, 170, -8));
        for (String endpoint : List.of("from", "to")) {
            NodeType prior = node(before, diff.get(endpoint));
            NodeType saved = node(after, diff.get(endpoint));
            equal(SparkBatchSave.sameDesign(prior, saved), true);
            equal(mapExpressions(mapper(saved)), mapExpressions(mapper(prior)));
            equal(mapExpressions(mapper(saved)).size(), 7);
        }
        var savedIn = flow(after, diff.get("inputLabel"));
        var savedOut = flow(after, diff.get("outputLabel"));
        equal(List.of(savedIn.getSource(), savedIn.getTarget(), savedOut.getSource(), savedOut.getTarget()),
            List.of(diff.get("from"), diff.get("node"), diff.get("node"), diff.get("to")));
        var downstream = mapper(node(after, diff.get("to")));
        equal(downstream.getInputTables().getFirst().getName(), savedOut.getLabel());
        equal(savedOut.getLabel(), "madeRows");
        equal(downstream.getOutputTables().getFirst().getExpressionFilter(), "madeRows.emittedAt != null");
        equal(mapExpressions(downstream).getFirst(), "madeRows.emittedAt");
        equal(downstream.getVarTables().getFirst().getMapperTableEntries().getFirst().getExpression(), "madeRows.batchNumber + 1");
        equal(List.of(savedOut.getConnectorName(), savedOut.getMetaname()), List.of("FLOW", diff.get("node")));
        equal(savedOut.isSetOutputId(), false);
        var oldInput = table(replaced, "FLOW").getColumn();
        var oldOutput = table(replaced, "OUTPUT_1").getColumn();
        var javaOutput = table(java, "FLOW").getColumn();
        equal(List.of(oldInput.size(), oldOutput.size(), javaOutput.size()), List.of(7, 7, 7));
        equal(EcoreUtil.equals(oldInput, oldOutput), false);
        equal(EcoreUtil.equals(oldOutput, javaOutput), true);
    }

    private static void tMapFailures(Path root, String request, ProcessType before, Map<String, Object> diff,
            SparkBatchSave.Planner nativePlan) throws Exception {
        var wrongBinding = EcoreUtil.copy(before);
        mapper(node(wrongBinding, diff.get("to"))).getInputTables().getFirst().setName("privateWrongBinding");
        var rejected = new Fixture(root.resolve("wrong-tmap-binding"), true, true, wrongBinding);
        var refusal = assertPlanRefused(rejected, request, nativePlan);
        equal(refusal.get("reason"), "downstream-tmap-input-binding-mismatch");
        equal(refusal.toString().contains("privateWrongBinding"), false);

        var removedReference = EcoreUtil.copy(before);
        var removedId = flow(before, diff.get("inputLabel")).getTarget();
        mapper(node(removedReference, diff.get("to"))).getOutputTables().getFirst().getMapperTableEntries()
            .getFirst().setExpression("globalMap.get(\"" + removedId + "_VALUE\")");
        rejected = new Fixture(root.resolve("removed-tmap-reference"), true, true, removedReference);
        refusal = assertPlanRefused(rejected, request, nativePlan);
        equal(refusal.get("reason"), "removed-node-reference");
        equal(refusal.toString().contains(removedId), false);

        var unresolved = new Fixture(root.resolve("unresolved-tmap"), true, true, before);
        var target = node(unresolved.item().getProcess(), diff.get("to"));
        var unresolvedData = MapperFactory.eINSTANCE.createMapperData();
        ((InternalEObject) unresolvedData).eSetProxyURI(URI.createURI("memory:/privateUnresolvedMapper#record"));
        target.setNodeData(unresolvedData);
        // Only the live object has the unresolved proxy. Without the early guard the ordinary
        // disk check would see a different mapper (or serialize the proxy) before planning.
        refusal = unresolved.run(request, nativePlan);
        equal(refusal.get("stage"), "plan");
        equal(refusal.get("applied"), false);
        equal(refusal.get("reason"), "downstream-tmap-unresolved-proxy");
        equal(refusal.toString().contains("privateUnresolvedMapper"), false);
        equal(target.getNodeData() == unresolvedData && unresolvedData.eIsProxy(), true);
        equal(unresolved.effects, List.of());
        equal(SparkBatchSave.sameDesign(before, unresolved.readPersisted()), true);

        var unavailable = new Fixture(root.resolve("tmap-provider-failure"), true, true, before);
        refusal = assertPlanRefused(unavailable, request,
            (process, op) -> SparkBatchGraph.plan(process, op, (id, x, y) -> {
                throw new IllegalStateException("privateProviderError /secret/fixture");
            }, ignored -> jobletDefinition()));
        equal(refusal.get("error"), "IllegalStateException");
        equal(refusal.containsKey("reason"), false);
        equal(refusal.toString().contains("privateProviderError"), false);

        var corrupted = new Fixture(root.resolve("tmap-corrupted-after-save"), true, true, before);
        corrupted.corruptTMap = (String) diff.get("to");
        var result = corrupted.run(confirm(request, modelRevision(corrupted.item())), nativePlan);
        equal(result.get("ok"), false);
        equal(result.get("applied"), "unknown");
        equal(result.get("stage"), "verifyPersisted");
        equal(corrupted.effects, List.of("lock", "save", "reload", "unlock", "reload"));
        equal(mapExpressions(mapper(node(corrupted.readPersisted(), diff.get("to")))).getFirst(), "\"wrong expression\"");
        corrupted.checkBackup(result);
    }

    private static Map<String, Object> assertPlanRefused(Fixture fixture, String request, SparkBatchSave.Planner planner)
            throws Exception {
        byte[] design = Files.readAllBytes(fixture.designPath);
        byte[] properties = Files.readAllBytes(fixture.propsPath);
        String revision = modelRevision(fixture.item());
        var result = fixture.run(confirm(request, revision), planner);
        equal(result.get("ok"), false);
        equal(result.get("applied"), false);
        equal(result.get("stage"), "plan");
        equal(result.containsKey("backupId"), false);
        equal(fixture.effects, List.of());
        equal(modelRevision(fixture.item()), revision);
        equal(Arrays.equals(design, Files.readAllBytes(fixture.designPath)), true);
        equal(Arrays.equals(properties, Files.readAllBytes(fixture.propsPath)), true);
        try (var files = Files.list(fixture.backupRoot)) { equal(files.count(), 0L); }
        return result;
    }

    private static NodeType javaTemplate(String id, int x, int y) {
        var java = node("tJava", id, x, y);
        java.setComponentVersion("0.101");
        ((org.talend.designer.core.model.utils.emf.talendfile.ElementParameterType)
            java.getElementParameter().getFirst()).setField("TEXT");
        java.getElementParameter().add(McpActivator.param("ACTIVATE", "CHECK", "true"));
        java.getElementParameter().add(McpActivator.param("CODE", "MEMO_EDITOR_JAVA", "// provider default"));
        java.getElementParameter().add(McpActivator.param("CLASS_CODE", "MEMO_EDITOR_JAVA", "// provider default"));
        for (String flag : JAVA_FLAGS) java.getElementParameter().add(McpActivator.param(flag, "CHECK", "true"));
        var table = EMF.createMetadataType();
        table.setConnector("FLOW");
        table.setName(id);
        table.setLabel(id);
        java.getMetadata().add(table);
        return java;
    }

    private static JobletProcess jobletDefinition() {
        var process = JobletFactory.eINSTANCE.createJobletProcess();
        for (String direction : List.of("INPUT", "OUTPUT")) {
            var port = JobletFactory.eINSTANCE.createJobletNode();
            port.setComponentName(direction);
            port.setInput(direction.equals("INPUT"));
            port.getElementParameter().add(McpActivator.param("UNIQUE_NAME", "TEXT", direction + "_1"));
            process.getJobletNodes().add(port);
        }
        return process;
    }

    private static void success(Fixture fixture) throws Exception {
        byte[] before = Files.readAllBytes(fixture.designPath);
        var preview = fixture.preview();
        equal(preview.get("ok"), true);
        equal(preview.get("applied"), false);
        equal(preview.get("type"), "MapReduceProcessItemImpl");
        equal(preview.containsKey("backupId"), false);
        equal(fixture.effects, List.of());
        try (var files = Files.list(fixture.backupRoot)) { equal(files.count(), 0L); }
        equal(java.util.Arrays.equals(before, Files.readAllBytes(fixture.designPath)), true);
        var expectedRevision = (String) preview.get("revision");
        var saved = fixture.apply(expectedRevision);
        equal(saved.get("ok"), true);
        equal(saved.get("applied"), true);
        equal(saved.get("changes"), preview.get("changes"));
        equal(saved.get("previousRevision"), expectedRevision);
        equal(saved.get("revision"), modelRevision(fixture.item()));
        equal(Objects.equals(saved.get("revision"), expectedRevision), false);
        equal(fixture.effects, List.of("lock", "save", "reload", "unlock", "reload"));
        fixture.checkBackup(saved);
        var persisted = fixture.readPersisted();
        equal(nodeId(persisted.getNode().getLast()), fixture.replace ? "sink_1" : "tJava_1");
        var inserted = (NodeType) persisted.getNode().get(fixture.replace ? 1 : 2);
        equal(inserted.getPosX(), fixture.replace ? 60 : 70);
        equal(inserted.getPosY(), 80);
        var incoming = (ConnectionType) persisted.getConnection().getFirst();
        var outgoing = (ConnectionType) persisted.getConnection().getLast();
        equal(List.of(incoming.getSource(), incoming.getTarget(), incoming.getLabel()), List.of("source_1", "tJava_1", "row1"));
        equal(List.of(outgoing.getSource(), outgoing.getTarget(), outgoing.getLabel(), outgoing.getConnectorName(), outgoing.getMetaname()),
            List.of("tJava_1", "sink_1", "row2", "FLOW", "tJava_1"));
        equal(outgoing.isSetOutputId(), false);
        equal(((NodeType) persisted.getNode().getFirst()).getPosX(), 10);
        equal(persisted.getScreenshot()[0], (byte) 7);
    }

    private static String payload(String operations, String pin) {
        return "{\"project\":\"" + PROJECT + "\",\"item\":\"" + ID + "\",\"ops\":[" + operations + "]"
            + (pin == null ? "" : ",\"dryRun\":false,\"confirm\":true,\"expectedRevision\":" + quote(pin)) + "}";
    }

    private static SparkBatchGraph.Plan plan(ProcessType graph, EditJobGraph.Request request) {
        var expected = EcoreUtil.copy(graph);
        var incoming = (ConnectionType) expected.getConnection().getFirst();
        incoming.setTarget("tJava_1");
        if (Json.map(request.ops().getFirst()).get("op").equals("insertSparkJava")) {
            expected.getNode().add(node("tJava", "tJava_1", 70, 80));
            expected.getConnection().add(edge("tJava_1", "sink_1", "row2", "FLOW", "tJava_1"));
            return new SparkBatchGraph.Plan(expected, "{\"op\":\"insertSparkJava\",\"node\":\"tJava_1\"}");
        }
        expected.getNode().set(1, node("tJava", "tJava_1", 60, 80));
        var outgoing = (ConnectionType) expected.getConnection().getLast();
        outgoing.setSource("tJava_1");
        outgoing.setConnectorName("FLOW");
        outgoing.setMetaname("tJava_1");
        outgoing.unsetOutputId();
        return new SparkBatchGraph.Plan(expected, "{\"op\":\"replaceSparkJoblet\",\"node\":\"tJava_1\"}");
    }

    private static ProcessType initial(boolean replace) {
        var graph = EMF.createProcessType();
        graph.setFramework("Spark");
        graph.setJobType("Big_Data_Batch");
        graph.setScreenshot(new byte[] {7, 11});
        var source = node("tFixedFlowInput", "source_1", 10, 20);
        var metadata = EMF.createMetadataType();
        metadata.setName("source_1");
        metadata.setConnector("FLOW");
        var column = EMF.createColumnType();
        column.setName("message");
        column.setType("id_String");
        column.setNullable(false);
        metadata.getColumn().add(column);
        source.getMetadata().add(metadata);
        graph.getNode().add(source);
        if (replace) graph.getNode().add(node("SyntheticJoblet", "joblet_1", 60, 80));
        graph.getNode().add(node("tLogRow", "sink_1", 130, 20));
        graph.getConnection().add(edge("source_1", replace ? "joblet_1" : "sink_1", "row1", "FLOW", "source_1"));
        if (replace) {
            var outgoing = edge("joblet_1", "sink_1", "row2", "JOBLET_OUTPUT", "jobletOutput");
            outgoing.setOutputId(0);
            graph.getConnection().add(outgoing);
        }
        return graph;
    }

    private static NodeType node(String component, String id, int x, int y) {
        var node = EMF.createNodeType();
        node.setComponentName(component);
        node.setPosX(x);
        node.setPosY(y);
        var name = EMF.createElementParameterType();
        name.setName("UNIQUE_NAME");
        name.setValue(id);
        node.getElementParameter().add(name);
        return node;
    }

    private static String nodeId(Object node) {
        return EditJobGraph.parameter(((NodeType) node).getElementParameter(), "UNIQUE_NAME").getValue();
    }

    private static ConnectionType edge(String source, String target, String label, String connector, String meta) {
        var edge = EMF.createConnectionType();
        edge.setSource(source);
        edge.setTarget(target);
        edge.setLabel(label);
        edge.setConnectorName(connector);
        edge.setMetaname(meta);
        edge.setOffsetLabelX(17);
        return edge;
    }

    private static final class Fixture {
        final Project project = new Project(PROJECT);
        final RepositoryContext context = new RepositoryContext();
        final boolean remote, replace;
        final Path designPath, propsPath, backupRoot;
        final List<String> effects = new ArrayList<>();
        final IProxyRepositoryFactory factory = proxy(IProxyRepositoryFactory.class, this::call);
        final Property baseline;
        Property visible;
        MapReduceProcessItem lockedOriginal;
        List<?> originalEdges, originalNodes;
        Date time;
        byte[] originalDesignBytes, lockedPropsBytes;
        String corruptTMap;
        String corruptCodeNode;
        String corruptJavaFlag;
        String flagToCorrupt;
        SaveFault saveFault = SaveFault.NONE;
        String splitLookup;
        boolean unloadedSplitResources;
        boolean unloadedFreshOnLookup;
        ERepositoryStatus freeStatus = DEFAULT;
        boolean editorOpen, lockRefused, throwDuringLock, driftBeforeSave, driftAfterBackup, throwBeforeSave, throwAfterSave,
            corruptLayout, corruptScreenshot, staleViewAfterReload, ignoreUnlock, unexpectedReleaseStatus;

        Fixture(Path root, boolean remote, boolean replace) throws Exception {
            this(root, remote, replace, initial(replace));
        }

        Fixture(Path root, boolean remote, boolean replace, ProcessType design) throws Exception {
            this.remote = remote;
            this.replace = replace;
            Files.createDirectories(root);
            backupRoot = Files.createDirectory(root.resolve(".talend-mcp"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            var projectDir = Files.createDirectory(root.resolve("project"));
            designPath = projectDir.resolve("Synthetic_0.1.item");
            propsPath = projectDir.resolve("Synthetic_0.1.properties");
            project.setTechnicalLabel(PROJECT);
            context.setUser(PROPS.createUser());
            context.getUser().setLogin("spark-test@example.invalid");
            resource(resources(), root.resolve("users.xmi")).getContents().add(context.getUser());
            writeGraph(design);
            visible = property(readPersisted());
            visible.eResource().save(Map.of());
            baseline = property(readPersisted());
        }

        Object call(String method, Object[] args) throws Exception {
            return switch (method) {
                case "getLastVersion" -> {
                    if ("original-drift".equals(splitLookup) && effects.contains("save")) {
                        ((NodeType) lockedOriginal.getProcess().getNode().getFirst()).setPosX(99);
                    }
                    if ("lookup-unloads-fresh".equals(splitLookup) && effects.contains("reload") && !unloadedFreshOnLookup) {
                        unloadVisibleResources();
                        visible = property(readPersisted());
                        unloadedFreshOnLookup = true;
                    }
                    if (driftBeforeSave && item().getProcess().getNode().size() == 3 && !effects.contains("reload")) {
                        driftBeforeSave = false;
                        replacePersistedX(99);
                    }
                    if (driftAfterBackup && time != null) {
                        try (var files = Files.list(backupRoot)) {
                            if (files.findFirst().isPresent()) {
                                driftAfterBackup = false;
                                replacePersistedX(99);
                            }
                        }
                    }
                    var result = staleViewAfterReload && effects.contains("reload") ? baseline : visible;
                    yield proxy(IRepositoryViewObject.class, (name, ignored) -> switch (name) {
                        case "getId" -> result.getId();
                        case "getVersion" -> result.getVersion();
                        case "getLabel" -> result.getLabel();
                        case "getProperty" -> result;
                        case "isDeleted" -> false;
                        default -> throw new AssertionError(name);
                    });
                }
                case "isUserReadOnlyOnCurrentProject" -> false;
                case "getRepositoryContext" -> context;
                case "getProject" -> project.getEmfProject();
                case "getStatus" -> time == null ? freeStatus : LOCK_BY_USER;
                case "getLockInfo" -> time == null ? new LockInfo("", "", null)
                    : new LockInfo(context.getUser().getLogin(), remote ? "remote-studio" : "studio", time);
                case "lock" -> {
                    effects.add("lock");
                    if (lockRefused) yield false;
                    lockedOriginal = item();
                    originalEdges = List.copyOf(item().getProcess().getConnection());
                    originalNodes = List.copyOf(item().getProcess().getNode());
                    time = new Date();
                    updateState(item());
                    visible.eResource().save(Map.of());
                    originalDesignBytes = Files.readAllBytes(designPath);
                    lockedPropsBytes = Files.readAllBytes(propsPath);
                    if (throwDuringLock) throw new IllegalStateException("private-provider-user /secret/path");
                    yield true;
                }
                case "save" -> {
                    effects.add("save");
                    try (var files = Files.list(backupRoot)) {
                        var dirs = files.toList();
                        equal(dirs.size(), 1);
                        checkBackupFiles(dirs.getFirst());
                    }
                    equal(args[0], project);
                    equal(args[1], lockedOriginal);
                    equal(item().getProcess().getNode().getFirst() == originalNodes.getFirst(), true);
                    equal(item().getProcess().getNode().getLast() == originalNodes.getLast(), replace);
                    equal(item().getProcess().getConnection().getFirst() == originalEdges.getFirst(), true);
                    if (replace) equal(item().getProcess().getConnection().getLast() == originalEdges.getLast(), true);
                    if (throwBeforeSave) throw new IllegalStateException("native save threw before write");
                    writeGraph(item().getProcess());
                    if (corruptLayout) replacePersistedX(99);
                    if (corruptScreenshot) {
                        var disk = readPersisted();
                        disk.getScreenshot()[0]++;
                        writeGraph(disk);
                    }
                    if (corruptTMap != null) {
                        var disk = readPersisted();
                        mapper(node(disk, corruptTMap)).getOutputTables().getFirst().getMapperTableEntries().getFirst()
                            .setExpression("\"wrong expression\"");
                        writeGraph(disk);
                    }
                    if (corruptCodeNode != null) {
                        var disk = readPersisted();
                        EditJobGraph.parameter(node(disk, corruptCodeNode).getElementParameter(), "CODE").setValue("// synthetic undesired write");
                        writeGraph(disk);
                    }
                    if (corruptJavaFlag != null) {
                        var disk = readPersisted();
                        EditJobGraph.parameter(node(disk, corruptJavaFlag).getElementParameter(), flagToCorrupt).setValue("true");
                        writeGraph(disk);
                    }
                    if (saveFault == SaveFault.ATTACHED_CHANGED_GRAPH || saveFault == SaveFault.DETACH_CHANGED_OLD_GRAPH) {
                        ((NodeType) item().getProcess().getNode().getFirst()).setPosX(99);
                    }
                    if (saveFault.name().startsWith("DETACH_")) {
                        var prior = item();
                        if (saveFault == SaveFault.DETACH_WRONG_DISK) replacePersistedX(99);
                        if (saveFault == SaveFault.DETACH_WRONG_STAMP) time = new Date(time.getTime() + 1000);
                        visible = property(readPersisted());
                        if (saveFault == SaveFault.DETACH_WRONG_ID) visible.setLabel("Different");
                        if (saveFault == SaveFault.DETACH_DESIGN) {
                            prior.getProcess().eResource().getContents().remove(prior.getProcess());
                        } else {
                            prior.getProperty().eResource().getContents().remove(prior.getProperty());
                        }
                    }
                    if ("no-native-transfer".equals(splitLookup)) {
                        resource(resources(), designPath).getContents().add(item().getProcess());
                    }
                    if (saveFault.name().startsWith("RESOURCE_SET_")) {
                        var prior = item();
                        Resource props = prior.getProperty().eResource();
                        var process = prior.getProcess();
                        Resource design = process.eResource();
                        if (saveFault == SaveFault.RESOURCE_SET_PROPERTY_MISSING) {
                            props.getResourceSet().getResources().remove(props);
                        } else if (saveFault == SaveFault.RESOURCE_SET_DESIGN_MISSING) {
                            design.getResourceSet().getResources().remove(design);
                        } else {
                            Resource newDesign = resource(resources(), saveFault == SaveFault.RESOURCE_SET_TRANSFER_WRONG_URI
                                ? designPath.resolveSibling("wrong.item") : designPath);
                            newDesign.getContents().add(process); // native handler reparents the very same ProcessType
                            if (saveFault == SaveFault.RESOURCE_SET_NATIVE_SCREENSHOT_CHANGE) process.setScreenshot(null);
                            if (saveFault == SaveFault.RESOURCE_SET_TRANSFER_WRONG_STAMP) time = new Date(time.getTime() + 1000);
                            if (saveFault == SaveFault.RESOURCE_SET_TRANSFER_WRONG_GRAPH) replacePersistedX(99);
                        }
                        boolean same = splitLookup != null && splitLookup.startsWith("same");
                        visible = same ? prior.getProperty() : property(readPersisted());
                        if (splitLookup != null && !same) {
                            resource(resources(), designPath).getContents().add(item().getProcess());
                            if (splitLookup.equals("identity")) visible.setLabel("Different");
                            if (splitLookup.equals("stamp")) time = new Date(time.getTime() + 1000);
                            if (splitLookup.equals("graph")) ((NodeType) item().getProcess().getNode().getFirst()).setPosX(99);
                            if (splitLookup.equals("disk")) replacePersistedX(99);
                        }
                    }
                    if (saveFault == SaveFault.REBOUND_PROPERTY) item().setProperty(PROPS.createProperty());
                    if (saveFault == SaveFault.REBOUND_DESIGN) item().setProcess(EMF.createProcessType());
                    if (saveFault == SaveFault.URI_MISSING) item().getProcess().eResource().setURI(null);
                    if (saveFault == SaveFault.URI_DRIFT) item().getProcess().eResource().setURI(
                        URI.createFileURI(designPath.resolveSibling("wrong.item").toString()));
                    if (throwAfterSave) throw new IllegalStateException("native save threw after write");
                    yield null;
                }
                case "reload" -> {
                    effects.add("reload");
                    if ("stale".equals(splitLookup)) yield visible;
                    var previousDesign = item().getProcess();
                    if (saveFault == SaveFault.DETACH_STALE_RELOAD) yield visible;
                    if (saveFault == SaveFault.DETACH_STAMP_DRIFT_ON_RELOAD) time = new Date(time.getTime() + 1000);
                    if (splitLookup != null && !"alias".equals(splitLookup) && !unloadedSplitResources) {
                        unloadVisibleResources();
                        unloadedSplitResources = true;
                    }
                    visible = property(readPersisted());
                    if ("alias".equals(splitLookup)) {
                        var target = item().getProcess().eResource();
                        target.getContents().clear();
                        target.getContents().add(previousDesign);
                        item().setProcess(previousDesign);
                    }
                    if ("reload-graph".equals(splitLookup)) ((NodeType) item().getProcess().getNode().getFirst()).setPosX(99);
                    if ("reload-stamp".equals(splitLookup)) time = new Date(time.getTime() + 1000);
                    if ("same-stamp-loss".equals(splitLookup)) time = null;
                    if ("repeated".equals(splitLookup)) {
                        Property attached = visible;
                        visible = property(readPersisted());
                        resource(resources(), designPath).getContents().add(item().getProcess());
                        yield attached;
                    }
                    yield visible;
                }
                case "unlock" -> {
                    effects.add("unlock");
                    equal(args[0], item());
                    equal(args[0] == lockedOriginal, false);
                    if ("unlock-throws".equals(splitLookup)) throw new IllegalStateException("private synthetic provider error");
                    if (!ignoreUnlock) {
                        time = null;
                        if (unexpectedReleaseStatus) freeStatus = ERepositoryStatus.WARN;
                        updateState(item());
                        visible.eResource().save(Map.of());
                    }
                    yield null;
                }
                default -> throw new AssertionError(method);
            };
        }

        private void unloadVisibleResources() {
            Property prior = visible;
            var priorItem = item();
            var process = priorItem.getProcess();
            // In-memory fixtures must be marked loaded for Resource.unload to invalidate them.
            var properties = (FixtureResource) prior.eResource();
            var design = (FixtureResource) process.eResource();
            properties.markLoaded();
            design.markLoaded();
            equal(properties.isLoaded() && design.isLoaded(), true);
            properties.unload();
            design.unload();
            equal(properties.isLoaded() || design.isLoaded(), false);
            equal(properties.getContents().isEmpty() && design.getContents().isEmpty(), true);
            equal(prior.eResource() == null && priorItem.eResource() == null && process.eResource() == null, true);
            equal(prior.eIsProxy() && priorItem.eIsProxy() && process.eIsProxy(), true);
        }

        private Property property(ProcessType process) {
            var item = MapRedPropertiesFactory.eINSTANCE.createMapReduceProcessItem();
            item.setState(PROPS.createItemState());
            item.getState().setPath("Synthetic");
            updateState(item);
            var prop = PROPS.createProperty();
            prop.setId(ID);
            prop.setLabel("Synthetic");
            prop.setVersion("0.1");
            prop.getAdditionalProperties().put("FRAMEWORK", "Spark");
            item.setProperty(prop);
            item.setProcess(process);
            var resources = resources();
            resource(resources, designPath).getContents().add(process);
            var props = resource(resources, propsPath);
            props.getContents().add(prop);
            props.getContents().add(item.getState());
            props.getContents().add(item);
            return prop;
        }

        private void updateState(MapReduceProcessItem item) {
            boolean localLock = !remote && time != null;
            item.getState().setLocked(localLock);
            item.getState().setLocker(localLock ? context.getUser() : null);
            item.getState().setLockDate(localLock ? time : null);
        }

        private MapReduceProcessItem item() { return (MapReduceProcessItem) visible.getItem(); }
        private Map<String, Object> preview() throws Exception { return run(null); }
        private String pin() throws Exception { return (String) preview().get("revision"); }
        private Map<String, Object> apply(String pin) throws Exception { return run(pin); }
        private Map<String, Object> run(String pin) throws Exception {
            return run(payload(replace ? REPLACE : INSERT, pin), SparkBatchSaveTest::plan);
        }
        private Map<String, Object> run(String payload, SparkBatchSave.Planner planner) {
            var save = new SparkBatchSave(factory, project::getTechnicalLabel, id -> editorOpen, planner, backupRoot);
            return Json.map(Json.parse(save.edit(project, EditJobGraph.parse(payload))));
        }

        private void checkBackup(Map<String, Object> receipt) throws Exception {
            String id = String.valueOf(receipt.get("backupId"));
            equal(id.matches("graph-backup-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"), true);
            equal(receipt.toString().contains(backupRoot.toString()), false);
            checkBackupFiles(backupRoot.resolve(id));
        }

        private void checkBackupFiles(Path dir) throws Exception {
            equal(Files.isSymbolicLink(dir), false);
            equal(PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)), "rwx------");
            checkBackupFile(dir.resolve("design.item"), originalDesignBytes);
            checkBackupFile(dir.resolve("locked.properties"), lockedPropsBytes);
        }

        private static void checkBackupFile(Path path, byte[] expected) throws Exception {
            equal(Files.isSymbolicLink(path), false);
            equal(PosixFilePermissions.toString(Files.getPosixFilePermissions(path)), "rw-------");
            equal(Arrays.equals(expected, Files.readAllBytes(path)), true);
        }

        private void replacePersistedX(int x) throws Exception {
            var graph = readPersisted();
            ((NodeType) graph.getNode().getFirst()).setPosX(x);
            writeGraph(graph);
        }

        private void writeGraph(ProcessType graph) throws Exception {
            var file = resource(resources(), designPath);
            file.getContents().add(EcoreUtil.copy(graph));
            file.save(Map.of());
        }

        private ProcessType readPersisted() throws Exception { return readGraph(designPath); }
    }

    private static ProcessType readGraph(Path path) throws Exception {
        var file = resource(resources(), path);
        try (var input = Files.newInputStream(path)) { file.load(input, Map.of()); }
        return (ProcessType) file.getContents().getFirst();
    }

    private static ResourceSetImpl resources() {
        var resources = new ResourceSetImpl();
        resources.getPackageRegistry().put(TalendFilePackage.eNS_URI, TalendFilePackage.eINSTANCE);
        resources.getPackageRegistry().put(PropertiesPackage.eNS_URI, PropertiesPackage.eINSTANCE);
        resources.getPackageRegistry().put(MapRedPropertiesPackage.eNS_URI, MapRedPropertiesPackage.eINSTANCE);
        resources.getPackageRegistry().put(MapperPackage.eNS_URI, MapperPackage.eINSTANCE);
        resources.getResourceFactoryRegistry().getExtensionToFactoryMap().put("*", (Resource.Factory) FixtureResource::new);
        return resources;
    }

    private static final class FixtureResource extends TalendXMIResource {
        FixtureResource(URI uri) { super(uri); }
        void markLoaded() { setLoaded(true); }
    }

    private static Resource resource(ResourceSetImpl resources, Path file) {
        return resources.createResource(URI.createFileURI(file.toAbsolutePath().toString()));
    }

    @FunctionalInterface
    private interface Answer { Object get(String method, Object[] args) throws Throwable; }

    private static <T> T proxy(Class<T> type, Answer answer) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
            (proxy, method, args) -> answer.get(method.getName(), args)));
    }

    private static void refuses(java.util.concurrent.Callable<?> call, String expected) throws Exception {
        try {
            call.call();
        } catch (IllegalArgumentException | IllegalStateException failure) {
            if (failure.getMessage().contains(expected)) return;
            throw failure;
        }
        throw new AssertionError("expected refusal: " + expected);
    }

    private static void equal(Object actual, Object expected) {
        if (!Objects.equals(actual, expected)) throw new AssertionError("expected " + expected + ", got " + actual);
    }
}
