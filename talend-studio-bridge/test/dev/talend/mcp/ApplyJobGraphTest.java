package dev.talend.mcp;

import static dev.talend.mcp.EditJobGraph.parameter;
import static dev.talend.mcp.McpActivator.param;
import static dev.talend.mcp.McpActivator.quote;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.impl.ResourceSetImpl;
import org.talend.commons.runtime.model.emf.TalendXMIResource;
import org.talend.core.model.properties.Item;
import org.talend.core.model.properties.JobletProcessItem;
import org.talend.core.model.properties.ProcessItem;
import org.talend.core.model.properties.Property;
import org.talend.core.model.properties.PropertiesFactory;
import org.talend.core.model.properties.PropertiesPackage;
import org.talend.core.model.repository.IRepositoryViewObject;
import org.talend.designer.core.model.utils.emf.talendfile.ConnectionType;
import org.talend.designer.core.model.utils.emf.talendfile.MetadataType;
import org.talend.designer.core.model.utils.emf.talendfile.NodeType;
import org.talend.designer.core.model.utils.emf.talendfile.ProcessType;
import org.talend.designer.core.model.utils.emf.talendfile.TalendFileFactory;
import org.talend.designer.core.model.utils.emf.talendfile.TalendFilePackage;
import org.talend.designer.joblet.model.JobletFactory;
import org.talend.designer.joblet.model.JobletPackage;
import org.talend.designer.joblet.model.JobletProcess;
import org.talend.designer.sparkjoblet.model.sparkJobletProperties.SparkJobletPropertiesFactory;
import org.talend.designer.sparkjoblet.model.sparkJobletProperties.SparkJobletPropertiesPackage;

/** Exercises the apply plan and native XMI outside a running Studio or repository. */
public final class ApplyJobGraphTest {
    private static final TalendFileFactory EMF = TalendFileFactory.eINSTANCE;
    private static final String OLD_CODE = "output.value = \"old\";";
    private static final String NEW_CODE = "// α & <value>\noutput.value = \"new\";";
    private static final String NEW_IMPORT = "import java.util.ArrayList;";
    private static final String CODE_OP = op("param", "CODE", NEW_CODE) + "," + op("param", "IMPORT", NEW_IMPORT);

    public static void main(String[] args) throws Exception {
        var root = Path.of(args[0]);
        var spark = fixture(root, true);
        exercise(spark, true);
        exercise(fixture(root, false), false);
        refusals(spark);
        explicitParamValue(fixture(root.resolve("param-value"), true));
        persistedLayoutRollback(fixture(root.resolve("persisted-layout"), false), fixture(root.resolve("persisted-layout"), true));
        layoutChangedDuringSave(fixture(root.resolve("layout"), true));
        failedRollback(fixture(root.resolve("rollback"), false), fixture(root.resolve("rollback"), true));
    }

    private static void exercise(Fixture fixture, boolean spark) throws Exception {
        byte[] before = Files.readAllBytes(fixture.path());
        var noop = run(fixture, true, "", "0.1", failSave());
        equal(noop.get("ok"), true);
        equal(noop.get("dryRun"), true);
        equal(noop.get("changes"), List.of());
        var preview = run(fixture, true, CODE_OP, "0.1", failSave());
        equal(preview.get("ok"), true);
        var diff = Json.map(Json.list(preview.get("changes")).getFirst());
        equal(diff.get("node"), "java_1");
        equal(diff.get("name"), "CODE");
        equal(diff.get("before"), OLD_CODE);
        equal(diff.get("after"), NEW_CODE);
        equal(Json.map(Json.list(preview.get("changes")).getLast()).get("after"), NEW_IMPORT);
        equal(code(fixture.process()), OLD_CODE);
        equal(Arrays.equals(before, Files.readAllBytes(fixture.path())), true);

        var apply = run(fixture, false, CODE_OP, "0.1", item -> {
            equal(item, fixture.item());
            if (spark) fixture.process().setScreenshot(null); // The native Spark save clears this preview.
            fixture.resource().save(Map.of());
        });
        equal(apply.get("ok"), true);
        equal(apply.get("saved"), List.of(fixture.label()));
        var saved = reread(fixture.path());
        equal(saved instanceof JobletProcess, spark);
        equal(code(saved), NEW_CODE);
        var node = node(saved);
        equal(parameter(node.getElementParameter(), "CODE").getField(), spark ? "MEMO_EDITOR_JAVA" : "MEMO_JAVA");
        equal(parameter(node.getElementParameter(), "IMPORT").getValue(), NEW_IMPORT);
        equal(List.of(node.getPosX(), node.getPosY()), List.of(130, 170));
        equal(saved.getNode().size(), spark ? 1 : 2);
        var meta = (MetadataType) node.getMetadata().getFirst();
        equal(meta.getName(), "java_1");
        var connection = (ConnectionType) saved.getConnection().getFirst();
        equal(List.of(connection.getSource(), connection.getTarget(), connection.getConnectorName(), connection.getMetaname()),
            List.of("java_1", "OUTPUT_1", "FLOW", "java_1"));
        if (spark) {
            var port = ((JobletProcess) saved).getJobletNodes().getFirst();
            equal(List.of(port.getPosX(), port.getPosY()), List.of(500, 300));
            equal(parameter(port.getElementParameter(), "UNIQUE_NAME").getValue(), "OUTPUT_1");
        }
        System.out.println("PASS: " + fixture.label() + " empty preview, code preview and persisted XMI; layout unchanged");
    }

    private static void refusals(Fixture spark) throws Exception {
        byte[] before = Files.readAllBytes(spark.path());
        refuse(() -> run(spark, false, CODE_OP, "stale", failSave()), "version mismatch");
        refuse(() -> run(spark, false, CODE_OP + "," + op("param", "MISSING", ""), "0.1", failSave()), "parameter not found");
        refuse(() -> run(spark, false, op("param", "UNIQUE_NAME", "renamed"), "0.1", failSave()), "rename a component safely");
        refuse(() -> run(spark, false, op("addNode", "tSqlRow", ""), "0.1", failSave()), "unknown op kind");
        var unsupported = new Fixture("Routine", PropertiesFactory.eINSTANCE.createRoutineItem(), null, null, null);
        refuse(() -> run(unsupported, true, "", "0.1", failSave()), "unsupported item type");
        equal(code(spark.process()), NEW_CODE);
        equal(Arrays.equals(before, Files.readAllBytes(spark.path())), true);
        System.out.println("PASS: stale version, invalid parameter, unsafe rename, structural add and non-design item refused");
    }

    private static void explicitParamValue(Fixture fixture) throws Exception {
        var properties = file(fixture.item().eResource());
        byte[] before = Files.readAllBytes(fixture.path());
        byte[] beforeProps = Files.readAllBytes(properties);
        for (String valueField : List.of("", ",\"value\":null", ",\"value\":42")) {
            String ops = op("param", "IMPORT", NEW_IMPORT)
                + ",{\"kind\":\"param\",\"node\":\"java_1\",\"name\":\"CODE\"" + valueField + "}";
            refuse(() -> run(fixture, true, ops, "0.1", failSave()), "explicit string value");
            refuse(() -> run(fixture, false, ops, "0.1", failSave()), "explicit string value");
            equal(code(fixture.process()), OLD_CODE);
            equal(parameter(node(fixture.process()).getElementParameter(), "IMPORT").getValue(), "// no imports");
            equal(Arrays.equals(before, Files.readAllBytes(fixture.path())), true);
            equal(Arrays.equals(beforeProps, Files.readAllBytes(properties)), true);
        }
        String clear = op("param", "CODE", "");
        var preview = run(fixture, true, clear, "0.1", failSave());
        equal(Json.map(Json.list(preview.get("changes")).getFirst()).get("after"), "");
        equal(code(fixture.process()), OLD_CODE);
        var result = run(fixture, false, clear, "0.1", item -> fixture.resource().save(Map.of()));
        equal(result.get("ok"), true);
        equal(result.get("saved"), List.of(fixture.label()));
        equal(code(fixture.process()), "");
        equal(code(reread(fixture.path())), "");
        System.out.println("PASS: missing, null and non-string param values refused; explicit empty string persisted");
    }

    private static void persistedLayoutRollback(Fixture earlier, Fixture current) throws Exception {
        var earlierProps = earlier.item().eResource();
        var currentProps = current.item().eResource();
        var original = Map.of(earlier.resource(), Files.readAllBytes(earlier.path()),
            current.resource(), Files.readAllBytes(current.path()),
            earlierProps, Files.readAllBytes(file(earlierProps)),
            currentProps, Files.readAllBytes(file(currentProps)));
        var plan = Map.<String, Object>of("items", List.of(entry(earlier, CODE_OP, "0.1"), entry(current, CODE_OP, "0.1")));
        var result = Json.map(Json.parse(McpActivator.runPlan(plan, false,
            ref -> view(ref.equals(earlier.label()) ? earlier : current), id -> false, item -> {
                var fixture = item == earlier.item() ? earlier : current;
                fixture.resource().save(Map.of());
                var writtenProperties = resources().getResource(item.eResource().getURI(), true);
                ((Property) writtenProperties.getContents().getFirst()).setDescription("written by save");
                writtenProperties.save(Map.of());
                equal(Arrays.equals(original.get(item.eResource()), Files.readAllBytes(file(item.eResource()))), false);
                if (fixture == current) {
                    // A detached read/write corrupts only the persisted layout, not the live design.
                    equal(code(reread(earlier.path())), NEW_CODE);
                    var writtenDesign = resources().getResource(current.resource().getURI(), true);
                    var written = (JobletProcess) writtenDesign.getContents().getFirst();
                    equal(code(written), NEW_CODE);
                    node(written).setPosX(999);
                    writtenDesign.save(Map.of());
                    equal(node(current.process()).getPosX(), 130);
                    equal(node(reread(current.path())).getPosX(), 999);
                }
            })));
        equal(result.get("ok"), false);
        equal(result.get("failed"), current.label());
        equal(result.get("stage"), "verifyPersisted");
        equal(result.get("saved"), List.of());
        equal(result.get("rolledBack"), List.of(earlier.label(), current.label()));
        equal(result.get("rollbackFailed"), List.of());
        for (var entry : original.entrySet()) {
            equal(Arrays.equals(entry.getValue(), Files.readAllBytes(file(entry.getKey()))), true);
            equal(entry.getKey().getErrors().size(), 0);
        }
        var restoredJob = (ProcessItem) ((Property) earlierProps.getContents().getFirst()).getItem();
        var restoredJoblet = (JobletProcessItem) ((Property) currentProps.getContents().getFirst()).getItem();
        equal(restoredJob.getProcess(), earlier.resource().getContents().getFirst());
        equal(restoredJoblet.getJobletProcess(), current.resource().getContents().getFirst());
        for (var process : List.of(restoredJob.getProcess(), restoredJoblet.getJobletProcess())) {
            equal(code(process), OLD_CODE);
            equal(parameter(node(process).getElementParameter(), "IMPORT").getValue(), "// no imports");
            equal(List.of(node(process).getPosX(), node(process).getPosY()), List.of(130, 170));
        }
        System.out.println("PASS: disk-only Spark layout change detected at verifyPersisted; Job and Joblet files and models restored");
    }

    private static void layoutChangedDuringSave(Fixture fixture) throws Exception {
        byte[] before = Files.readAllBytes(fixture.path());
        var properties = fixture.item().eResource();
        var propsPath = Path.of(properties.getURI().toFileString());
        byte[] beforeProps = Files.readAllBytes(propsPath);
        var result = run(fixture, false, CODE_OP, "0.1", item -> {
            node(fixture.process()).setPosX(999);
            fixture.resource().save(Map.of()); // Native save mutated both the live model and the file.
            item.getProperty().setDescription("save also touched properties");
            properties.save(Map.of());
        });
        equal(result.get("ok"), false);
        equal(result.get("stage"), "verifyLive");
        equal(result.get("rolledBack"), List.of(fixture.label()));
        equal(Arrays.equals(before, Files.readAllBytes(fixture.path())), true);
        equal(Arrays.equals(beforeProps, Files.readAllBytes(propsPath)), true);
        equal(node(reread(fixture.path())).getPosX(), 130);
        System.out.println("PASS: save changing live and persisted layout refused; both original files restored");
    }

    private static void failedRollback(Fixture earlier, Fixture current) throws Exception {
        var plan = Map.<String, Object>of("items", List.of(entry(earlier, CODE_OP, "0.1"), entry(current, CODE_OP, "0.1")));
        var result = Json.map(Json.parse(McpActivator.runPlan(plan, false,
            ref -> view(ref.equals(earlier.label()) ? earlier : current), id -> false, item -> {
                if (item == earlier.item()) {
                    earlier.resource().save(Map.of());
                } else {
                    current.resource().save(Map.of());
                    // Both files become unrestorable only after the second native save has written.
                    for (var fixture : List.of(earlier, current)) {
                        Files.delete(fixture.path());
                        Files.createDirectory(fixture.path());
                        Files.writeString(fixture.path().resolve("blocks-restore"), "occupied");
                    }
                    throw new IllegalStateException("save failed after write");
                }
            })));
        equal(result.get("ok"), false);
        equal(result.containsKey("saved"), false);
        equal(result.get("applied"), "unknown");
        equal(result.get("failed"), current.label());
        equal(result.get("stage"), "save");
        equal(result.get("potentiallyChanged"), List.of(earlier.label(), current.label()));
        equal(result.get("rollbackFailures"), List.of(Map.of("item", earlier.label(), "stage", "restoreFiles"),
            Map.of("item", current.label(), "stage", "restoreFiles")));
        equal(Files.isDirectory(earlier.path()) && Files.isDirectory(current.path()), true);
        System.out.println("PASS: failed restoration reports unknown and per-item stages for earlier and current writes");
    }

    private record Fixture(String label, Item item, ProcessType process, Resource resource, Path path) {}

    private static Fixture fixture(Path root, boolean spark) throws Exception {
        Files.createDirectories(root);
        String label = spark ? "SparkJoblet" : "StandardJob";
        var resources = resources();
        var path = root.resolve(label + ".item");
        var design = resources.createResource(URI.createFileURI(path.toString()));
        var properties = resources.createResource(URI.createFileURI(root.resolve(label + ".properties").toString()));
        Item item;
        ProcessType process;
        if (spark) {
            var joblet = SparkJobletPropertiesFactory.eINSTANCE.createSparkJobletProcessItem();
            var jobletProcess = JobletFactory.eINSTANCE.createJobletProcess();
            joblet.setJobletProcess(jobletProcess);
            jobletProcess.setFramework("Spark");
            jobletProcess.setJobType("Big_Data_Batch");
            jobletProcess.setScreenshot(new byte[] {1, 2, 3});
            var port = JobletFactory.eINSTANCE.createJobletNode();
            port.setComponentName("OUTPUT");
            port.setPosX(500);
            port.setPosY(300);
            port.getElementParameter().add(param("UNIQUE_NAME", "TEXT", "OUTPUT_1"));
            jobletProcess.getJobletNodes().add(port);
            item = joblet;
            process = jobletProcess;
        } else {
            var job = PropertiesFactory.eINSTANCE.createProcessItem();
            process = EMF.createProcessType();
            job.setProcess(process);
            item = job;
        }
        var node = EMF.createNodeType();
        node.setComponentName("tJava");
        node.setPosX(130);
        node.setPosY(170);
        node.getElementParameter().add(param("UNIQUE_NAME", "TEXT", "java_1"));
        node.getElementParameter().add(param("CODE", spark ? "MEMO_EDITOR_JAVA" : "MEMO_JAVA", OLD_CODE));
        node.getElementParameter().add(param("IMPORT", "MEMO_EDITOR_IMPORT", "// no imports"));
        var meta = EMF.createMetadataType();
        meta.setConnector("FLOW");
        meta.setName("java_1");
        node.getMetadata().add(meta);
        process.getNode().add(node);
        if (!spark) {
            var sink = EMF.createNodeType();
            sink.setComponentName("tLogRow");
            sink.getElementParameter().add(param("UNIQUE_NAME", "TEXT", "OUTPUT_1"));
            process.getNode().add(sink);
        }
        var link = EMF.createConnectionType();
        link.setSource("java_1");
        link.setTarget("OUTPUT_1");
        link.setConnectorName("FLOW");
        link.setMetaname("java_1");
        process.getConnection().add(link);
        var property = PropertiesFactory.eINSTANCE.createProperty();
        property.setId("_" + label);
        property.setLabel(label);
        property.setVersion("0.1");
        item.setProperty(property);
        properties.getContents().add(property);
        properties.getContents().add(item);
        design.getContents().add(process);
        design.save(Map.of());
        properties.save(Map.of());
        return new Fixture(label, item, process, design, path);
    }

    private static ResourceSetImpl resources() {
        var resources = new ResourceSetImpl();
        resources.getResourceFactoryRegistry().getExtensionToFactoryMap().put("*", (Resource.Factory) TalendXMIResource::new);
        for (var pkg : List.of(TalendFilePackage.eINSTANCE, JobletPackage.eINSTANCE, PropertiesPackage.eINSTANCE,
                SparkJobletPropertiesPackage.eINSTANCE)) {
            resources.getPackageRegistry().put(pkg.getNsURI(), pkg);
        }
        return resources;
    }

    private static ProcessType reread(Path path) {
        var resource = resources().getResource(URI.createFileURI(path.toString()), true);
        equal(resource.getErrors().size(), 0);
        return (ProcessType) resource.getContents().getFirst();
    }

    private static Path file(Resource resource) {
        return Path.of(resource.getURI().toFileString());
    }

    private static Map<String, Object> run(Fixture fixture, boolean dryRun, String ops, String version,
            McpActivator.ApplyItemSave save) throws Exception {
        var plan = Map.<String, Object>of("items", List.of(entry(fixture, ops, version)));
        return Json.map(Json.parse(McpActivator.runPlan(plan, dryRun, ref -> {
            equal(ref, fixture.label());
            return view(fixture);
        }, id -> false, save)));
    }

    private static Map<String, Object> entry(Fixture fixture, String ops, String version) {
        return Map.of("item", fixture.label(), "expectedVersion", version, "ops", Json.list(Json.parse("[" + ops + "]")));
    }

    private static IRepositoryViewObject view(Fixture fixture) {
        var property = fixture.item().getProperty();
        if (property == null) {
            property = PropertiesFactory.eINSTANCE.createProperty();
            property.setId("_" + fixture.label());
            property.setLabel(fixture.label());
            property.setVersion("0.1");
            fixture.item().setProperty(property);
        }
        var target = property;
        return (IRepositoryViewObject) Proxy.newProxyInstance(ApplyJobGraphTest.class.getClassLoader(),
            new Class<?>[] {IRepositoryViewObject.class}, (proxy, method, args) -> switch (method.getName()) {
                case "getProperty" -> target;
                case "getId" -> target.getId();
                case "getLabel" -> target.getLabel();
                case "getVersion" -> target.getVersion();
                default -> throw new AssertionError(method);
            });
    }

    private static McpActivator.ApplyItemSave failSave() {
        return item -> { throw new AssertionError("unexpected save"); };
    }

    private static String op(String kind, String name, String value) {
        return """
            {"kind":%s,"node":"java_1","name":%s,"value":%s}
            """.formatted(quote(kind), quote(name), quote(value));
    }

    private static NodeType node(ProcessType process) {
        return (NodeType) process.getNode().getFirst();
    }

    private static String code(ProcessType process) {
        return parameter(node(process).getElementParameter(), "CODE").getValue();
    }

    private static void refuse(RunnableWithException action, String reason) throws Exception {
        try {
            action.run();
        } catch (IllegalArgumentException | IllegalStateException expected) {
            if (expected.getMessage().contains(reason)) return;
            throw expected;
        }
        throw new AssertionError("expected refusal: " + reason);
    }

    private interface RunnableWithException { void run() throws Exception; }

    private static void equal(Object actual, Object expected) {
        if (!Objects.equals(actual, expected)) throw new AssertionError("expected " + expected + ", got " + actual);
    }
}
