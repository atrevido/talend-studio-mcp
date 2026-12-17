package dev.talend.mcp;

import static dev.talend.mcp.EditJobGraph.parameter;
import static dev.talend.mcp.McpActivator.param;
import static dev.talend.mcp.McpActivator.quote;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.impl.ResourceSetImpl;
import org.talend.commons.runtime.model.emf.TalendXMIResource;
import org.talend.core.model.properties.PropertiesFactory;
import org.talend.core.model.properties.PropertiesPackage;
import org.talend.designer.core.model.utils.emf.talendfile.ColumnType;
import org.talend.designer.core.model.utils.emf.talendfile.ConnectionType;
import org.talend.designer.core.model.utils.emf.talendfile.MetadataType;
import org.talend.designer.core.model.utils.emf.talendfile.NodeType;
import org.talend.designer.core.model.utils.emf.talendfile.ProcessType;
import org.talend.designer.core.model.utils.emf.talendfile.TalendFileFactory;
import org.talend.designer.core.model.utils.emf.talendfile.TalendFilePackage;
import org.talend.designer.joblet.model.JobletFactory;
import org.talend.designer.joblet.model.JobletPackage;
import org.talend.designer.joblet.model.JobletProcess;
import org.talend.designer.sparkjoblet.model.sparkJobletProperties.SparkJobletProcessItem;
import org.talend.designer.sparkjoblet.model.sparkJobletProperties.SparkJobletPropertiesFactory;
import org.talend.designer.sparkjoblet.model.sparkJobletProperties.SparkJobletPropertiesPackage;

/** Native EMF/XMI lifecycle on synthetic files; the Studio palette/designer export is a fixture. */
public final class SparkJobletGraphTest {
    private static final TalendFileFactory EMF = TalendFileFactory.eINSTANCE;
    private static final String SCHEMA = "[{\"name\":\"message\",\"type\":\"id_String\",\"nullable\":false}]";
    private static final String SOURCE = """
        {"op":"addNode","node":"source_1","component":"tFixedFlowInput","column":12,"row":20,
         "parameters":{"NB_ROWS":2,"VALUES":["hello",7]}},
        {"op":"setSchema","node":"source_1","schema":[{"name":"message","type":"id_String","nullable":false},
          {"name":"amount","type":"id_Integer"}]}
        """;
    private static final String SQL = """
        {"op":"addNode","node":"sql_1","component":"tSqlRow","column":24,"row":20,
         "parameters":{"SQL_QUERY":"SELECT message FROM inputRows"}},
        {"op":"setSchema","node":"sql_1","schema":%s},
        {"op":"connect","from":"source_1","to":"sql_1","label":"inputRows","connector":"FLOW"}
        """.formatted(SCHEMA);
    private static final String SINK = """
        {"op":"addNode","node":"sink_1","component":"tLogRow","column":36,"row":20,
         "parameters":{"PRINT_HEADER":true}},
        {"op":"setSchema","node":"sink_1","schema":%s}
        """.formatted(SCHEMA);
    private static final String SQL_PATH = SOURCE + "," + SQL + "," + SINK + "," + link("sql_1", "sink_1", "projected");
    private static final String DIRECT_SOURCE = """
        {"op":"addNode","node":"source_1","component":"tFixedFlowInput","column":12,"row":20,
         "parameters":{"NB_ROWS":1,"VALUES":["hello"]}},
        {"op":"setSchema","node":"source_1","schema":%s}
        """.formatted(SCHEMA);
    private static final String DIRECT_PATH = link("source_1", "sink_1", "rows") + "," + SINK + "," + DIRECT_SOURCE;
    private static final String ANCHORED_PATH = SINK + "," + link("oldSource", "sink_1", "rows");

    public static void main(String[] args) throws Exception {
        var root = Path.of(args[0]).toAbsolutePath();
        Files.createDirectories(root);
        sqlPath(root);
        directPath(root);
        attachment(root);
        invalidBatches(root);
        rejectedLockDoesNotReleaseCompetitor();
        stalePersistedBaseline(root);
        existingCorruption(root, true);
        existingCorruption(root, false);
        System.out.println("PASS: structural Spark Joblet plans, isolated native EMF/XMI readback and save guards");
    }

    private static void sqlPath(Path root) throws Exception {
        var fixture = fixture(root, "spark-joblet-structural", true, false);
        byte[] before = Files.readAllBytes(fixture.file);
        var dryRun = request(SQL_PATH, null);
        var token = McpActivator.pinnedGraphRevision(fixture.item, dryRun);
        var branch = plan(fixture, dryRun);
        var changes = stage(fixture, branch);
        equal(changes.diffs.size(), 8);
        equal(fixture.process.getNode().size(), 2);
        equal(fixture.process.getConnection().size(), 1);
        equal(Arrays.equals(before, Files.readAllBytes(fixture.file)), true);

        String payload = payload(SQL_PATH, token);
        var write = EditJobGraph.parse(payload);
        equal(write.dryRun(), false);
        equal(McpActivator.pinnedGraphRevision(fixture.item, write), token);
        var revision = save(fixture, write);
        if (revision.equals(token)) throw new AssertionError("revision did not change");
        var saved = process(load(fixture.file));
        equal(saved.getNode().size(), 5);
        equal(saved.getConnection().size(), 3);
        equal(saved.getSubjob().size(), 2);
        equal(saved.getJobletNodes().size(), 1);
        equal(saved.getJobletNodes().getFirst().getPosX(), 40);
        equal(node(saved, "oldSource").getPosY(), 40);
        equal(value(node(saved, "oldSink"), "PRINT_HEADER"), "false");
        equal(column(node(saved, "oldSource")).getName(), "message");
        equal(node(saved, "source_1").getPosX(), 120);
        equal(node(saved, "sink_1").getPosY(), 200);
        equal(column(node(saved, "sql_1")).getType(), "id_String");
        equal(table(node(saved, "sql_1")).getColumn().size(), 1);
        equal(value(node(saved, "sql_1"), "SQL_QUERY"), "\"SELECT message FROM inputRows\"");
        equal(value(node(saved, "source_1"), "NB_ROWS"), "2");
        equal(value(node(saved, "sink_1"), "PRINT_HEADER"), "true");
        var last = (ConnectionType) saved.getConnection().getLast();
        equal(List.of(last.getSource(), last.getTarget(), last.getLabel(), last.getMetaname()),
            List.of("sql_1", "sink_1", "projected", "sql_1"));
        var old = (ConnectionType) saved.getConnection().getFirst();
        equal(List.of(old.getSource(), old.getTarget(), old.getLabel(), old.getMetaname()),
            List.of("oldSource", "oldSink", "oldRows", "oldSource"));
        var requestPath = root.resolve("spark-joblet-structural-request.json");
        Files.writeString(requestPath, payload);
        String xmi = Files.readString(fixture.file);
        equal(xmi.contains("framework=") || xmi.contains("jobType="), false);
        System.out.println("PASS: SQL FLOW branch and old model preserved; request=" + requestPath + "; XMI=" + fixture.file);
    }

    private static void directPath(Path root) throws Exception {
        var fixture = fixture(root, "spark-joblet-direct", true);
        save(fixture, request(DIRECT_PATH, null));
        var saved = process(load(fixture.file));
        equal(saved.getNode().size(), 4);
        equal(saved.getConnection().size(), 2);
        var added = (ConnectionType) saved.getConnection().getLast();
        equal(List.of(added.getSource(), added.getTarget(), added.getLabel()), List.of("source_1", "sink_1", "rows"));
        equal(List.of(saved.getFramework(), saved.getJobType()), List.of("Spark", "Big_Data_Batch"));
        System.out.println("PASS: direct FLOW, operations need not be in topological order");
    }

    private static void attachment(Path root) throws Exception {
        var compatible = fixture(root, "spark-joblet-anchor", false);
        save(compatible, request(ANCHORED_PATH, null));
        var saved = process(load(compatible.file));
        equal(saved.getNode().size(), 2);
        equal(saved.getSubjob().size(), 1);
        var edge = (ConnectionType) saved.getConnection().getFirst();
        equal(List.of(edge.getSource(), edge.getTarget(), edge.getMetaname()), List.of("oldSource", "sink_1", "oldSource"));
        equal(value(node(saved, "oldSource"), "NB_ROWS"), "17");
        equal(table(node(saved, "oldSource")).getName(), "oldSource");

        var mismatched = fixture(root, "spark-joblet-anchor-mismatch", false);
        var metadata = table(node(mismatched.process, "oldSource"));
        metadata.setName("differentTable");
        refuse(() -> plan(mismatched, request(ANCHORED_PATH, null)), "ambiguous or unsupported FLOW metadata");
        equal(mismatched.process.getConnection().size(), 0);
        equal(metadata.getName(), "differentTable");
        System.out.println("PASS: matching free existing FLOW anchor; mismatched metaname refused without changing its schema");
    }

    private static void invalidBatches(Path root) throws Exception {
        var fixture = fixture(root, "spark-joblet-refused", true);
        byte[] original = Files.readAllBytes(fixture.file);
        refuse(() -> request(DIRECT_PATH + ",{\"op\":\"moveNode\",\"node\":\"oldSource\",\"column\":4,\"row\":1}", null),
            "separate batch");
        refuse(() -> EditJobGraph.parse(payload(DIRECT_PATH, null).replace("\"dryRun\":true", "\"dryRun\":false")),
            "expectedRevision is required");
        refuse(() -> McpActivator.pinnedGraphRevision(fixture.item, request(DIRECT_PATH, "0".repeat(64))), "revision missing or changed");
        refuse(() -> McpActivator.graphEditTarget(PropertiesFactory.eINSTANCE.createProcessItem(), request(DIRECT_PATH, null)),
            "no loaded graph");
        var ordinary = PropertiesFactory.eINSTANCE.createProcessItem();
        ordinary.setProcess(EMF.createProcessType());
        refuse(() -> McpActivator.graphEditTarget(ordinary, request(DIRECT_PATH, null)), "require a Spark Batch Joblet");
        refuse(() -> plan(fixture, request(DIRECT_PATH.replace("tLogRow", "tJava"), null)), "unsupported Spark component");
        refuse(() -> plan(fixture, request(DIRECT_PATH.replace("\"connector\":\"FLOW\"", "\"connector\":\"LOOKUP\""), null)),
            "only FLOW");
        refuse(() -> plan(fixture, request(DIRECT_PATH.replace("source_1", "OLDsource"), null)), "duplicate node ID");
        refuse(() -> plan(fixture, request(DIRECT_PATH.replace("\"column\":12,\"row\":20", "\"column\":8,\"row\":4"), null)),
            "grid cell already occupied");
        refuse(() -> plan(fixture, request(DIRECT_PATH + "," + link("sink_1", "source_1", "loop"), null)), "no cycles");
        refuse(() -> plan(fixture, request(SINK + "," + DIRECT_SOURCE, null)), "no cycles or disconnected");
        refuse(() -> plan(fixture, request(DIRECT_PATH.replace("\"to\":\"sink_1\"", "\"to\":\"INPUT_1\""), null)),
            "targets must be new nodes");
        refuse(() -> plan(fixture, request(SINK + "," + link("INPUT_1", "sink_1", "rows"), null)), "physical ports");
        refuse(() -> plan(fixture, request(DIRECT_PATH.replace("\"node\":\"sink_1\",\"schema\"", "\"node\":\"oldSource\",\"schema\""), null)),
            "one setSchema per new node");
        refuse(() -> plan(fixture, request(ANCHORED_PATH, null)), "output is not free");
        refuse(() -> plan(fixture, request(SQL_PATH.replace("SELECT message FROM", "SELECT amount FROM"), null)),
            "must match its projection");
        refuse(() -> plan(fixture, request(DIRECT_PATH.replaceFirst("\"nullable\":false", "\"nullable\":true"), null)),
            "must match its incoming FLOW schema");
        refuse(() -> plan(fixture, request(DIRECT_PATH + "," + link("source_1", "sink_1", "rows2"), null)),
            "FLOW port accepts at most one");
        var branch = plan(fixture, request(DIRECT_PATH, null));
        var malformedNative = exportedFixture(branch);
        ((ConnectionType) malformedNative.getConnection().getFirst()).setMetaname("not-the-source");
        refuse(() -> branch.stage(fixture.process, malformedNative), "endpoints, schema or name");
        var state = PropertiesFactory.eINSTANCE.createItemState();
        var user = PropertiesFactory.eINSTANCE.createUser();
        fixture.item.setState(state);
        state.setLocked(true);
        equal(McpActivator.GraphLockAttempt.capture(fixture.item, user, 0), null);
        equal(Arrays.equals(original, Files.readAllBytes(fixture.file)), true);
        equal(fixture.process.getNode().size(), 2);
        System.out.println("PASS: pin, lock, graph family, ports, topology, collisions and schema refusals");
    }

    private static void rejectedLockDoesNotReleaseCompetitor() {
        var properties = PropertiesFactory.eINSTANCE;
        var item = SparkJobletPropertiesFactory.eINSTANCE.createSparkJobletProcessItem();
        var state = properties.createItemState();
        item.setState(state);
        var user = properties.createUser();
        var witness = McpActivator.GraphLockAttempt.capture(item, user, 100);
        var stamp = new Date(101);
        var refusal = Json.map(Json.parse(McpActivator.acquireGraphLock(() -> {
            // Same-user competitor wins between capture and the native, non-mutating false result.
            state.setLocker(user);
            state.setLockDate(stamp);
            state.setLocked(true);
            equal(witness.ownsPartialLock(item, 102), true);
            return false;
        }, () -> {
            throw new AssertionError("normal lock refusal must not call partial cleanup");
        }, true)));
        equal(refusal.get("ok"), false);
        equal(refusal.get("applied"), false);
        equal(refusal.containsKey("lockRelease"), false);
        equal(state.isLocked(), true);
        equal(state.getLocker(), user);
        equal(state.getLockDate(), stamp);

        var partialItem = SparkJobletPropertiesFactory.eINSTANCE.createSparkJobletProcessItem();
        var partialState = properties.createItemState();
        partialItem.setState(partialState);
        var ownAttempt = McpActivator.GraphLockAttempt.capture(partialItem, user, 200);
        var thrown = Json.map(Json.parse(McpActivator.acquireGraphLock(() -> {
            partialState.setLocker(user);
            partialState.setLockDate(new Date(201));
            partialState.setLocked(true);
            throw new IllegalStateException("simulated failure after marking a lock");
        }, () -> {
            if (!ownAttempt.ownsPartialLock(partialItem, 202)) return false;
            partialState.setLocked(false);
            partialState.setLocker(null);
            partialState.setLockDate(null);
            return ownAttempt.cleared(partialItem);
        }, true)));
        equal(thrown.get("lockRelease"), "verified");
        equal(partialState.isLocked(), false);
        equal(state.isLocked(), true);
        System.out.println("PASS: false lock result never cleans up a competing same-user lock; exception can clean up proven ownership");
    }

    private static void stalePersistedBaseline(Path root) throws Exception {
        var fixture = fixture(root, "spark-joblet-stale-baseline", true);
        var changes = stage(fixture, plan(fixture, request(DIRECT_PATH, null)));
        var before = McpActivator.pinnedGraphRevision(fixture.item, request(DIRECT_PATH, null));
        var foreign = load(fixture.file);
        column(node(process(foreign), "oldSource")).setName("externalRevision");
        foreign.save(Map.of());
        byte[] external = Files.readAllBytes(fixture.file);
        var attempt = new McpActivator.GraphSaveAttempt();
        refuse(() -> attempt.write(fixture.item, changes, before, item -> { throw new AssertionError("stale plan saved"); }),
            "differs from the pinned live design before apply");
        equal(attempt.stage(), "verifyBaseline");
        equal(fixture.process.getNode().size(), 2);
        equal(column(node(fixture.process, "oldSource")).getName(), "message");
        equal(Arrays.equals(external, Files.readAllBytes(fixture.file)), true);
        System.out.println("PASS: live cache A / persisted B refused before any mutation or save");
    }

    private static void existingCorruption(Path root, boolean live) throws Exception {
        var fixture = fixture(root, live ? "spark-joblet-corrupt-live" : "spark-joblet-corrupt-disk", true);
        var request = request(SQL_PATH, null);
        var before = McpActivator.pinnedGraphRevision(fixture.item, request);
        var attempt = new McpActivator.GraphSaveAttempt();
        refuse(() -> attempt.write(fixture.item, stage(fixture, plan(fixture, request)), before, item -> {
            if (live) parameter(node(fixture.process, "oldSink").getElementParameter(), "PRINT_HEADER").setValue("true");
            fixture.resource.save(Map.of());
            if (!live) {
                var corrupted = load(fixture.file);
                column(node(process(corrupted), "oldSource")).setType("id_Long");
                corrupted.save(Map.of());
                equal(column(node(fixture.process, "oldSource")).getType(), "id_String");
            }
        }), live ? "changed the live Spark Joblet design" : "did not match the expected design on readback");
        equal(attempt.stage(), live ? "verifyLive" : "verifyPersisted");
        System.out.println("PASS: earlier " + (live ? "component parameter corruption on save" : "schema corruption on disk")
            + " is detected despite all new nodes being present");
    }

    private static EditJobGraph.Request request(String ops, String pin) {
        return EditJobGraph.parse(payload(ops, pin));
    }

    private static String payload(String ops, String pin) {
        return "{\"project\":\"TEST\",\"item\":\"_sparkJoblet\",\"grid\":10,\"confirm\":true,\"dryRun\":" + (pin == null)
            + (pin == null ? "" : ",\"expectedRevision\":" + quote(pin)) + ",\"ops\":[" + ops + "]}\n";
    }

    private static String link(String from, String to, String label) {
        return "{\"op\":\"connect\",\"from\":" + quote(from) + ",\"to\":" + quote(to)
            + ",\"label\":" + quote(label) + ",\"connector\":\"FLOW\"}";
    }

    private static SparkJobletGraph.Branch plan(Fixture fixture, EditJobGraph.Request request) {
        return SparkJobletGraph.plan((JobletProcess) McpActivator.graphEditTarget(fixture.item, request), request);
    }

    private static EditJobGraph.Changes stage(Fixture fixture, SparkJobletGraph.Branch branch) {
        return branch.stage(fixture.process, exportedFixture(branch));
    }

    private static String save(Fixture fixture, EditJobGraph.Request request) throws Exception {
        String before = McpActivator.pinnedGraphRevision(fixture.item, request);
        return new McpActivator.GraphSaveAttempt().write(fixture.item, stage(fixture, plan(fixture, request)), before,
            item -> fixture.resource.save(Map.of()));
    }

    // Fixture for the native Spark designer's detached export, not a reconstruction of its palette/OSGi runtime.
    private static ProcessType exportedFixture(SparkJobletGraph.Branch branch) {
        var process = EMF.createProcessType();
        for (var spec : branch.nodes()) {
            var node = addNode(process, spec.id(), spec.component(), spec.x(), spec.y(), spec.columns());
            if (spec.params() == null) continue;
            switch (spec.component()) {
                case "tFixedFlowInput" -> {
                    node.getElementParameter().add(param("USE_SINGLEMODE", "RADIO", "true"));
                    node.getElementParameter().add(param("NB_ROWS", "TEXT", spec.params().get("NB_ROWS").toString()));
                    var values = param("VALUES", "TABLE", "");
                    var literals = Json.list(spec.params().get("VALUES"));
                    for (int i = 0; i < literals.size(); i++) {
                        var name = EMF.createElementValueType();
                        name.setElementRef("SCHEMA_COLUMN");
                        name.setValue(spec.columns().get(i).name());
                        values.getElementValue().add(name);
                        var cell = EMF.createElementValueType();
                        cell.setElementRef("VALUE");
                        Object literal = literals.get(i);
                        cell.setValue(literal instanceof String text ? quote(text) : String.valueOf(literal));
                        values.getElementValue().add(cell);
                    }
                    node.getElementParameter().add(values);
                }
                case "tSqlRow" -> {
                    node.getElementParameter().add(param("SQL_CONTEXT", "CLOSED_LIST", "SparkSession"));
                    node.getElementParameter().add(param("SQL_QUERY", "MEMO", quote((String) spec.params().get("SQL_QUERY"))));
                }
                case "tLogRow" -> node.getElementParameter().add(param("PRINT_HEADER", "CHECK", spec.params().get("PRINT_HEADER").toString()));
                default -> throw new AssertionError(spec.component());
            }
        }
        for (var link : branch.links()) addLink(process, link.from(), link.to(), link.label());
        addSubjob(process, branch.nodes().getFirst().id());
        return process;
    }

    private record Fixture(SparkJobletProcessItem item, JobletProcess process, Resource resource, Path file) {}

    private static Fixture fixture(Path root, String label, boolean oldConnected) throws Exception {
        return fixture(root, label, oldConnected, true);
    }

    private static Fixture fixture(Path root, String label, boolean oldConnected, boolean explicitSparkType) throws Exception {
        var path = root.resolve(label + ".item");
        var design = resources().createResource(URI.createFileURI(path.toString()));
        var process = JobletFactory.eINSTANCE.createJobletProcess();
        if (explicitSparkType) {
            process.setFramework("Spark");
            process.setJobType("Big_Data_Batch");
        }
        var schema = List.of(new CreateJobGraph.Column("message", "id_String", false));
        var existing = addNode(process, "oldSource", "tFixedFlowInput", 80, 40, schema);
        existing.getElementParameter().add(param("NB_ROWS", "TEXT", "17"));
        if (oldConnected) {
            var sink = addNode(process, "oldSink", "tLogRow", 80, 110, schema);
            sink.getElementParameter().add(param("PRINT_HEADER", "CHECK", "false"));
            addLink(process, "oldSource", "oldSink", "oldRows");
        }
        addSubjob(process, "oldSource");
        var port = JobletFactory.eINSTANCE.createJobletNode();
        port.setComponentName("INPUT");
        port.setInput(true);
        port.setPosX(40);
        port.setPosY(80);
        port.getElementParameter().add(param("UNIQUE_NAME", "TEXT", "INPUT_1"));
        process.getJobletNodes().add(port);
        design.getContents().add(process);
        design.save(Map.of());
        var item = SparkJobletPropertiesFactory.eINSTANCE.createSparkJobletProcessItem();
        item.setJobletProcess(process);
        var property = PropertiesFactory.eINSTANCE.createProperty();
        property.setLabel(label);
        property.setId("_sparkJoblet");
        property.setVersion("0.1");
        item.setProperty(property);
        return new Fixture(item, process, design, path);
    }

    private static NodeType addNode(ProcessType process, String id, String component, int x, int y,
            List<CreateJobGraph.Column> schema) {
        var node = EMF.createNodeType();
        node.setComponentName(component);
        node.setComponentVersion("0.101");
        node.setPosX(x);
        node.setPosY(y);
        node.getElementParameter().add(param("UNIQUE_NAME", "TEXT", id));
        node.getElementParameter().add(param("ACTIVATE", "CHECK", "true"));
        var meta = EMF.createMetadataType();
        meta.setConnector("FLOW");
        meta.setName(id);
        meta.setLabel(id);
        for (var spec : schema) {
            var column = EMF.createColumnType();
            column.setName(spec.name());
            column.setType(spec.type());
            column.setNullable(spec.nullable());
            meta.getColumn().add(column);
        }
        node.getMetadata().add(meta);
        process.getNode().add(node);
        return node;
    }

    private static void addLink(ProcessType process, String from, String to, String label) {
        var edge = EMF.createConnectionType();
        edge.setConnectorName("FLOW");
        edge.setSource(from);
        edge.setTarget(to);
        edge.setMetaname(from);
        edge.setLabel(label);
        edge.getElementParameter().add(param("UNIQUE_NAME", "TEXT", label));
        process.getConnection().add(edge);
    }

    private static void addSubjob(ProcessType process, String head) {
        var subjob = EMF.createSubjobType();
        subjob.getElementParameter().add(param("UNIQUE_NAME", "TEXT", head));
        process.getSubjob().add(subjob);
    }

    private static Resource load(Path path) {
        var resource = resources().getResource(URI.createFileURI(path.toString()), true);
        equal(resource.getErrors().size(), 0);
        return resource;
    }

    private static ResourceSetImpl resources() {
        var resources = new ResourceSetImpl();
        resources.getResourceFactoryRegistry().getExtensionToFactoryMap().put("*", (Resource.Factory) TalendXMIResource::new);
        for (var pkg : List.of(TalendFilePackage.eINSTANCE, JobletPackage.eINSTANCE, PropertiesPackage.eINSTANCE,
                SparkJobletPropertiesPackage.eINSTANCE)) resources.getPackageRegistry().put(pkg.getNsURI(), pkg);
        return resources;
    }

    private static JobletProcess process(Resource resource) {
        return (JobletProcess) resource.getContents().getFirst();
    }

    private static NodeType node(ProcessType process, String id) {
        for (Object raw : process.getNode()) {
            var node = (NodeType) raw;
            if (id.equals(value(node, "UNIQUE_NAME"))) return node;
        }
        throw new AssertionError("missing node: " + id);
    }

    private static String value(NodeType node, String name) {
        return parameter(node.getElementParameter(), name).getValue();
    }

    private static MetadataType table(NodeType node) { return (MetadataType) node.getMetadata().getFirst(); }
    private static ColumnType column(NodeType node) { return (ColumnType) table(node).getColumn().getFirst(); }

    private static void equal(Object actual, Object expected) {
        if (!Objects.equals(actual, expected)) throw new AssertionError("expected " + expected + ", got " + actual);
    }

    private static void refuse(Action run, String reason) throws Exception {
        try {
            run.run();
        } catch (IllegalArgumentException | IllegalStateException expected) {
            if (expected.getMessage().contains(reason)) return;
            throw expected;
        }
        throw new AssertionError("expected refusal: " + reason);
    }

    private interface Action { void run() throws Exception; }
}
