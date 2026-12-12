package dev.talend.mcp;

import static dev.talend.mcp.EditJobGraph.parameter;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Date;
import java.util.Map;
import java.util.Objects;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.resource.impl.ResourceSetImpl;
import org.talend.commons.runtime.model.emf.TalendXMIResource;
import org.talend.core.model.properties.PropertiesFactory;
import org.talend.designer.core.model.utils.emf.talendfile.ConnectionType;
import org.talend.designer.core.model.utils.emf.talendfile.MetadataType;
import org.talend.designer.core.model.utils.emf.talendfile.NodeType;
import org.talend.designer.core.model.utils.emf.talendfile.ProcessType;
import org.talend.designer.core.model.utils.emf.talendfile.TalendFileFactory;
import org.talend.designer.core.model.utils.emf.talendfile.TalendFilePackage;

/** Exercises native EMF planning and validation without starting a Studio or touching any repository. */
public final class JobGraphTest {
    private static final TalendFileFactory EMF = TalendFileFactory.eINSTANCE;

    public static void main(String[] args) throws Exception {
        if (args.length != 0) {
            equal(args.length, 2);
            nativeScratch(Path.of(args[0]), false);
            nativeScratch(Path.of(args[1]), true);
        }
        standardEdits();
        sparkEdits();
        noOpAndInMemoryRevert();
        stockProcessCondition();
        partialLockOwnership();
        refusals();
        metadataRefusals();
        invalidCreation();
        uiLinkageFailure();
        System.out.println("PASS: native EMF graph edits, lock ownership, creation guards, UI linkage propagation");
    }

    private static void nativeScratch(Path file, boolean spark) throws Exception {
        byte[] before = Files.readAllBytes(file);
        var resources = new ResourceSetImpl();
        resources.getPackageRegistry().put(TalendFilePackage.eNS_URI, TalendFilePackage.eINSTANCE);
        var resource = new TalendXMIResource(URI.createFileURI(file.toAbsolutePath().toString()));
        resources.getResources().add(resource);
        try (var input = Files.newInputStream(file)) {
            resource.load(input, Map.of());
        }
        equal(resource.getErrors().size(), 0);
        var process = (ProcessType) resource.getContents().getFirst();
        String from = spark ? "sql_1" : "source_1";
        String label = spark ? "projected" : "sample";
        var sink = (NodeType) process.getNode().getLast();
        var incoming = (ConnectionType) process.getConnection().getLast();
        var schema = (MetadataType) sink.getMetadata().getFirst();
        var request = EditJobGraph.parse("""
            {"project":"TEST","item":"_offline","ops":[
              {"op":"renameNode","node":"sink_1","name":"SmokeSink_1"},
              {"op":"setNodeLabel","node":"sink_1","label":"Smoke sink"},
              {"op":"moveNode","node":"sink_1","column":43,"row":13},
              {"op":"renameFlow","from":"%s","to":"sink_1","label":"%s","name":"smokeRows"}
            ]}
            """.formatted(from, label));
        equal(request.dryRun(), true);
        equal(request.grid(), 10);
        var edits = EditJobGraph.plan(process, request, spark);
        equal(edits.diffs.size(), 4);
        equal(id(sink), "sink_1");
        equal(schema.getName(), "sink_1");
        equal(schema.getLabel(), "sink_1");
        equal(incoming.getLabel(), label);
        edits.apply(); // Only the detached resource in this JVM; never save the fixture.
        equal(id(sink), "SmokeSink_1");
        equal(parameter(sink.getElementParameter(), "LABEL").getValue(), "Smoke sink");
        equal(sink.getPosX(), 430);
        equal(sink.getPosY(), 130);
        equal(schema.getName(), "SmokeSink_1");
        equal(schema.getLabel(), "SmokeSink_1");
        equal(incoming.getSource(), from);
        equal(incoming.getTarget(), "SmokeSink_1");
        equal(incoming.getConnectorName(), "FLOW");
        equal(incoming.getLabel(), "smokeRows");
        equal(parameter(incoming.getElementParameter(), "UNIQUE_NAME").getValue(), "smokeRows");
        equal(edits.matches(), true);
        equal(Arrays.equals(before, Files.readAllBytes(file)), true);
        System.out.println("PASS: " + file.getFileName() + " native XMI, four edits in memory; file bytes unchanged");
    }

    private static void uiLinkageFailure() throws Exception {
        equal(McpActivator.ui(Runnable::run, () -> "native result"), "native result");
        var linkage = new NoClassDefFoundError("probe/MissingBundle");
        boolean[] callbackReturned = {false};
        try {
            McpActivator.ui(callback -> {
                callback.run();
                callbackReturned[0] = true;
            }, () -> { throw linkage; });
            throw new AssertionError("dispatched UI call returned instead of propagating its linkage error");
        } catch (NoClassDefFoundError error) {
            equal(error, linkage);
            equal(callbackReturned[0], true);
        }
    }

    private static void standardEdits() {
        ProcessType process = EMF.createProcessType();
        NodeType source = node(process, "tFixedFlowInput", "tFixedFlowInput_1", 10);
        var sourceSchema = (MetadataType) source.getMetadata().getFirst();
        sourceSchema.setLabel("tFixedFlowInput_1");
        NodeType sink = node(process, "tLogRow", "tLogRow_1", 500);
        ConnectionType main = edge(process, "FLOW", source, sink, "row1", "tFixedFlowInput_1");
        ConnectionType trigger = edge(process, "SUBJOB_OK", source, sink, "OnSubjobOk", null);
        var subjob = EMF.createSubjobType();
        subjob.getElementParameter().add(McpActivator.param("UNIQUE_NAME", "TEXT", "tFixedFlowInput_1"));
        process.getSubjob().add(subjob);
        var values = McpActivator.param("VALUES", "TABLE", "");
        for (String[] cell : new String[][] {{"SCHEMA_COLUMN", "message"}, {"VALUE", "\"hello with a \\\"quote\\\"\""}}) {
            var value = EMF.createElementValueType();
            value.setElementRef(cell[0]);
            value.setValue(cell[1]);
            values.getElementValue().add(value);
        }
        source.getElementParameter().add(values);
        var edit = plan(process, false, """
            {"op":"renameNode","node":"tFixedFlowInput_1","name":"Source_1"},
            {"op":"setNodeLabel","node":"tFixedFlowInput_1","label":"Constant source"},
            {"op":"moveNode","node":"tFixedFlowInput_1","column":7,"row":3},
            {"op":"renameFlow","from":"tFixedFlowInput_1","to":"tLogRow_1","label":"row1","name":"row1_out"}
            """);
        equal(edit.diffs.size(), 4);
        equal(id(source), "tFixedFlowInput_1");
        equal(main.getLabel(), "row1");
        equal(source.getPosX(), 10);
        edit.apply();
        equal(id(source), "Source_1");
        equal(parameter(source.getElementParameter(), "LABEL").getValue(), "Constant source");
        equal(source.getPosX(), 140);
        equal(source.getPosY(), 60);
        equal(sourceSchema.getName(), "Source_1");
        equal(sourceSchema.getLabel(), "Source_1");
        equal(parameter(subjob.getElementParameter(), "UNIQUE_NAME").getValue(), "Source_1");
        equal(main.getSource(), "Source_1");
        equal(main.getTarget(), "tLogRow_1");
        equal(main.getMetaname(), "Source_1");
        equal(main.getConnectorName(), "FLOW");
        equal(main.getLabel(), "row1_out");
        equal(parameter(main.getElementParameter(), "UNIQUE_NAME").getValue(), "row1_out");
        equal(trigger.getSource(), "Source_1");
        equal(trigger.getLabel(), "OnSubjobOk");
        equal(edit.matches(), true);
    }

    private static void noOpAndInMemoryRevert() {
        ProcessType process = EMF.createProcessType();
        NodeType source = node(process, "tFixedFlowInput", "source_1", 20);
        var noop = plan(process, false, """
            {"op":"moveNode","node":"source_1","column":1,"row":1},
            {"op":"setNodeLabel","node":"source_1","label":""},
            {"op":"renameNode","node":"source_1","name":"source_1"}
            """);
        equal(noop.empty(), true);
        source.unsetPosY();
        var edits = plan(process, false, """
            {"op":"moveNode","node":"source_1","column":4,"row":3},
            {"op":"setNodeLabel","node":"source_1","label":"A label"}
            """);
        edits.apply();
        equal(source.getPosX(), 80);
        equal(source.isSetPosY(), true);
        equal(parameter(source.getElementParameter(), "LABEL").getValue(), "A label");
        edits.revert();
        equal(source.getPosX(), 20);
        equal(source.isSetPosY(), false);
        equal(parameter(source.getElementParameter(), "LABEL"), null);
    }

    private static void sparkEdits() {
        ProcessType process = EMF.createProcessType();
        NodeType source = node(process, "tFixedFlowInput", "source_1", 10);
        NodeType sql = node(process, "tSqlRow", "sql_1", 100);
        var sqlSchema = (MetadataType) sql.getMetadata().getFirst();
        sqlSchema.setLabel("Projection schema");
        NodeType sink = node(process, "tLogRow", "sink_1", 500);
        var physical = EMF.createMetadataType();
        physical.setName("OUTPUT_1");
        physical.setConnector("OUTPUT_1");
        physical.setLabel("Physical output");
        sql.getMetadata().add(physical);
        var query = McpActivator.param("SQL_QUERY", "MEMO", "\"SELECT message FROM row1\"");
        sql.getElementParameter().add(query);
        ConnectionType in = edge(process, "FLOW", source, sql, "row1", "source_1");
        ConnectionType out = edge(process, "FLOW", sql, sink, "row2", "sql_1");
        ConnectionType port = edge(process, "OUTPUT_1", sql, sink, "physical", "OUTPUT_1");
        port.setOutputId(1);
        var edit = plan(process, true, """
            {"op":"renameFlow","from":"source_1","to":"sql_1","label":"row1","name":"row1_inputs"},
            {"op":"renameNode","node":"sql_1","name":"Projection"}
            """);
        equal(query.getValue(), "\"SELECT message FROM row1\"");
        edit.apply();
        equal(query.getValue(), "\"SELECT message FROM row1_inputs\"");
        equal(in.getLabel(), "row1_inputs");
        equal(in.getMetaname(), "source_1");
        equal(in.getTarget(), "Projection");
        equal(out.getSource(), "Projection");
        equal(out.getMetaname(), "Projection");
        equal(sqlSchema.getName(), "Projection");
        equal(sqlSchema.getLabel(), "Projection schema");
        equal(port.getSource(), "Projection");
        equal(port.getConnectorName(), "OUTPUT_1");
        equal(port.getMetaname(), "OUTPUT_1");
        equal(port.getOutputId(), 1);
        equal(physical.getName(), "OUTPUT_1");
        equal(physical.getLabel(), "Physical output");
    }

    private static void refusals() {
        ProcessType process = EMF.createProcessType();
        var source = node(process, "tFixedFlowInput", "source_1", 20);
        var sql = node(process, "tSqlRow", "sql_1", 200);
        var query = McpActivator.param("SQL_QUERY", "MEMO", "\"SELECT x FROM row1 JOIN other ON 1=1\"");
        sql.getElementParameter().add(query);
        var main = edge(process, "FLOW", source, sql, "row1", "source_1");
        edge(process, "OUTPUT_1", source, sql, "physical", "OUTPUT_1");
        refuse(() -> plan(process, true, """
            {"op":"moveNode","node":"source_1","column":2,"row":3},
            {"op":"renameFlow","from":"source_1","to":"sql_1","label":"row1","name":"renamed"}
            """), "unsupported tSqlRow SQL");
        refuse(() -> plan(process, true, """
            {"op":"renameFlow","from":"source_1","to":"sql_1","label":"physical","name":"renamed"}
            """), "not found or ambiguous");
        refuse(() -> plan(process, true, """
            {"op":"renameNode","node":"source_1","name":"Sql_1"}
            """), "name collision");
        refuse(() -> plan(process, true, """
            {"op":"moveNode","node":"source_1","column":10,"row":1}
            """), "already occupied");
        query.setValue("\"SELECT x FROM row1\"");
        var reference = McpActivator.param("COMMENT", "MEMO", "source_1_NB_LINE");
        sql.getElementParameter().add(reference);
        refuse(() -> plan(process, true, """
            {"op":"renameNode","node":"source_1","name":"Renamed"}
            """), "unresolved or ambiguous reference");
        sql.getElementParameter().remove(reference);
        String rename = """
            {"op":"renameNode","node":"source_1","name":"Renamed"}
            """;
        String dynamicKey = "globalMap.get(\"source\" + \"_1\" + \"_NB_LINE\")";
        for (String name : new String[] {"CODE_START", "CODE_MAIN", "CODE_END", "CONDITION", "OTHER_TEXT"}) {
            var dynamic = McpActivator.param(name, "TEXT", name.equals("OTHER_TEXT") ? dynamicKey : "context.dynamicLookup()");
            sql.getElementParameter().add(dynamic);
            refuse(() -> plan(process, true, rename), "unsupported executable");
            sql.getElementParameter().remove(dynamic);
        }
        var table = McpActivator.param("VALUES", "TABLE", "");
        var cell = EMF.createElementValueType();
        cell.setElementRef("VALUE");
        cell.setValue(dynamicKey);
        table.getElementValue().add(cell);
        sql.getElementParameter().add(table);
        refuse(() -> plan(process, true, rename), "unsupported table expression");
        equal(main.getLabel(), "row1");
        equal(source.getPosX(), 20);
        equal(id(source), "source_1");
        refuse(() -> EditJobGraph.parse("""
            {"project":"TEST","item":"_id","dryRun":false,"confirm":true,"ops":[{}]}
            """), "expectedRevision is required");
    }

    private static void metadataRefusals() {
        ProcessType process = EMF.createProcessType();
        var source = node(process, "tFixedFlowInput", "source_1", 20);
        var sink = node(process, "tLogRow", "sink_1", 200);
        var flow = edge(process, "FLOW", source, sink, "row1", "source_1");
        var owned = (MetadataType) source.getMetadata().getFirst();
        var extra = EMF.createMetadataType();
        extra.setConnector("FLOW");
        extra.setName("extra");
        source.getMetadata().add(extra);
        refuse(() -> plan(process, false, """
            {"op":"moveNode","node":"source_1","column":4,"row":3},
            {"op":"renameNode","node":"source_1","name":"extra"}
            """), "metadata name collision");
        equal(id(source), "source_1");
        equal(source.getPosX(), 20);
        equal(owned.getName(), "source_1");
        equal(extra.getName(), "extra");
        equal(flow.getSource(), "source_1");
        equal(flow.getMetaname(), "source_1");

        flow.setMetaname("missing");
        refuse(() -> plan(process, false, """
            {"op":"renameNode","node":"source_1","name":"Renamed"}
            """), "metaname does not resolve uniquely");
        equal(id(source), "source_1");
        equal(owned.getName(), "source_1");
        equal(flow.getSource(), "source_1");
        equal(flow.getMetaname(), "missing");

        flow.setMetaname("extra");
        plan(process, false, """
            {"op":"renameNode","node":"source_1","name":"Renamed"}
            """).apply();
        equal(id(source), "Renamed");
        equal(owned.getName(), "Renamed");
        equal(extra.getName(), "extra");
        equal(flow.getSource(), "Renamed");
        equal(flow.getMetaname(), "extra");
    }

    private static void stockProcessCondition() {
        ProcessType process = EMF.createProcessType();
        node(process, "tFixedFlowInput", "source_1", 20);
        var parameters = EMF.createParametersType();
        var condition = McpActivator.param("QUERY_CONDITION_IMPLICIT_CONTEXT", "MEMO_SQL", "\"\"");
        parameters.getElementParameter().add(condition);
        process.setParameters(parameters);
        String rename = """
            {"op":"renameNode","node":"source_1","name":"Renamed"}
            """;
        equal(plan(process, false, rename).empty(), false);
        equal(condition.getValue(), "\"\"");
        condition.setValue("\"\" + globalMap.get(\"source\" + \"_1\")");
        refuse(() -> plan(process, false, rename), "unsupported executable");
    }

    private static void partialLockOwnership() {
        var emf = PropertiesFactory.eINSTANCE;
        var item = emf.createProcessItem();
        var replacement = emf.createProcessItem();
        var state = emf.createItemState();
        var user = emf.createUser();
        var other = emf.createUser();
        item.setState(state);
        var attempt = McpActivator.GraphLockAttempt.capture(item, user, 100);
        equal(attempt.cleared(item), true);
        equal(attempt.ownsPartialLock(item, 200), false);

        state.setLockDate(new Date(150));
        state.setLocker(other);
        state.setLocked(true);
        equal(attempt.ownsPartialLock(item, 200), false);
        state.setLocker(user);
        equal(attempt.ownsPartialLock(item, 200), true);
        equal(attempt.ownsPartialLock(replacement, 200), false);
        equal(attempt.cleared(item), false);
        equal(McpActivator.GraphLockAttempt.capture(item, user, 100), null);
        equal(attempt.ownsPartialLock(item, 149), false);
        state.setLockDate(new Date(99));
        equal(attempt.ownsPartialLock(item, 200), false);
        state.setLockDate(null);
        equal(attempt.ownsPartialLock(item, 200), false);

        state.setLockDate(new Date(150));
        var copiedState = emf.createItemState();
        copiedState.setLockDate(new Date(150));
        copiedState.setLocked(true);
        copiedState.setLocker(user);
        item.setState(copiedState);
        equal(attempt.ownsPartialLock(item, 200), false);
        item.setState(state);
        state.setLocked(false);
        equal(attempt.cleared(item), false);
        equal(McpActivator.GraphLockAttempt.capture(item, user, 100), null);
        state.setLocker(null);
        state.setLockDate(null);
        equal(attempt.cleared(item), true);
    }

    private static void invalidCreation() {
        String base = """
            {"project":"TEST","label":"Example","kind":"standard",
            "nodes":[{"id":"src","component":"tFixedFlowInput","x":10,"y":20,
                      "schema":[{"name":"message","type":"id_String"}],"parameters":{"NB_ROWS":1,"VALUES":["hello"]}},
                     {"id":"sink","component":"tLogRow","x":30,"y":20,
                      "schema":[{"name":"message","type":"id_String"}],"parameters":{"PRINT_HEADER":true}}],
            "links":[{"from":"src","to":"sink","label":"row1","connector":"FLOW"}]}
            """;
        guard(base.replace("\"tFixedFlowInput\"", "\"tJava\""), "expected ordered component");
        guard(base.replace("[{\"name\":\"message\",\"type\":\"id_String\"}]", "[]"), "schema must have");
        guard(base.replace("[\"hello\"]", "[\"hello\",\"excess\"]"), "one literal");
        guard(base.replace("\"kind\":\"standard\"", "\"kind\":\"standard\",\"dryRun\":false"), "write refused");
        guard("{\"project\":\"TEST\",\"label\":\"Example\",\"kind\":\"standard\",\"nodes\":[],\"links\":[]}", "ordered Job path");
    }

    private static void guard(String payload, String reason) {
        var result = Json.map(Json.parse(McpActivator.createJobGraph(payload)));
        equal(result.get("ok"), false);
        equal(result.get("applied"), false);
        if (!result.get("error").toString().contains(reason)) throw new AssertionError(result);
    }

    private static EditJobGraph.Changes plan(ProcessType process, boolean spark, String ops) {
        return EditJobGraph.plan(process, EditJobGraph.parse(
            "{\"project\":\"TEST\",\"item\":\"_id\",\"grid\":20,\"ops\":[" + ops + "]}"), spark);
    }

    private static void refuse(Runnable action, String reason) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            if (expected.getMessage().contains(reason)) return;
            throw expected;
        }
        throw new AssertionError("expected refusal: " + reason);
    }

    private static NodeType node(ProcessType process, String component, String id, int x) {
        var node = EMF.createNodeType();
        node.setComponentName(component);
        node.setPosX(x);
        node.setPosY(20);
        node.getElementParameter().add(McpActivator.param("UNIQUE_NAME", "TEXT", id));
        var metadata = EMF.createMetadataType();
        metadata.setName(id);
        metadata.setConnector("FLOW");
        node.getMetadata().add(metadata);
        process.getNode().add(node);
        return node;
    }

    private static ConnectionType edge(ProcessType process, String connector, NodeType source, NodeType target,
            String label, String metaname) {
        var edge = EMF.createConnectionType();
        edge.setConnectorName(connector);
        edge.setSource(id(source));
        edge.setTarget(id(target));
        edge.setLabel(label);
        edge.setMetaname(metaname);
        edge.getElementParameter().add(McpActivator.param("UNIQUE_NAME", "TEXT", label));
        process.getConnection().add(edge);
        return edge;
    }

    private static String id(NodeType node) {
        return parameter(node.getElementParameter(), "UNIQUE_NAME").getValue();
    }

    private static void equal(Object actual, Object expected) {
        if (!Objects.equals(actual, expected)) throw new AssertionError("expected " + expected + ", got " + actual);
    }
}
