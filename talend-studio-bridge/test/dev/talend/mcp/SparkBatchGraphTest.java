package dev.talend.mcp;

import static dev.talend.mcp.EditJobGraph.parameter;
import static dev.talend.mcp.McpActivator.param;
import static dev.talend.mcp.McpActivator.quote;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.InternalEObject;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.impl.ResourceSetImpl;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.talend.commons.runtime.model.emf.TalendXMIResource;
import org.talend.designer.core.model.utils.emf.talendfile.ColumnType;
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
import org.talend.designer.mapper.model.emf.mapper.MapperPackage;
import org.talend.designer.xmlmap.model.emf.xmlmap.XmlmapFactory;

/** Real Talend EMF/XMI; only the Studio palette/designer and its Joblet lookup are fixture seams. */
public final class SparkBatchGraphTest {
    private static final TalendFileFactory EMF = TalendFileFactory.eINSTANCE;
    private static final List<String> INTERMEDIATE_FLAGS = List.of("START", "SUBTREE_START", "END_OF_FLOW");
    private static final String INSERT = """
        {"op":"insertSparkJava","from":"source_1","to":"sink_1","label":"readRows","newFlow":"patchedRows","column":11,"row":12}
        """;
    private static final String REPLACE = """
        {"op":"replaceSparkJoblet","node":"NativePiece_1"}
        """;
    private static final String NORMALIZE = """
        {"op":"normalizeSparkJavaFlags","node":"tJava_2"}
        """;
    private static final String BEFORE_CODE_1 = "// existing α\r\n";
    private static final String AFTER_CODE_1 = "int marker = 17;\n";
    private static final String AFTER_CODE_2 = "String text = \"雪 😀 <&>\";\r\n// preserve\tCRLF\r\n";
    private static final String INSERT_DIFF = """
        {"op":"insertSparkJava","node":"tJava_2","x":220,"y":240,"from":"source_1","to":"sink_1","inputLabel":"readRows","outputLabel":"patchedRows"}
        """;
    private static final String REPLACE_DIFF = """
        {"op":"replaceSparkJoblet","node":"tJava_2","x":222,"y":170,"from":"source_1","to":"sink_1","inputLabel":"readRows","outputLabel":"madeRows"}
        """;
    private static final String NORMALIZE_DIFF = """
        {"op":"normalizeSparkJavaFlags","node":"tJava_2","x":220,"y":240,"from":"source_1","to":"sink_1","inputLabel":"readRows","outputLabel":"patchedRows"}
        """;
    private static final String CODE_DIFF = """
        {"op":"setSparkJavaCode","updates":[
          {"node":"tJava_2","beforeSha256":"bd1a1c5008dadcf4da3346e17a9b5f7e753b91a13cc604dd3fd8b673474364d5","afterSha256":"c82b6730941394723bc3d03898d8f9ccd336d92a342b3a37673e2ee01fab457c"},
          {"node":"tJava_1","beforeSha256":"41777e6861cacb788f499002d789a9868dca4e057caac2743c47457864574c3a","afterSha256":"966cb8fb04c4b5afe93f8e8be13a5b82367daea09e84c5157b726430ea386546"}]}
        """;

    public static void main(String[] args) throws Exception {
        var root = Path.of(args[0]).toAbsolutePath();
        Files.createDirectories(root);
        insert(root, false);
        insert(root, true);
        replace(root, false);
        replace(root, true);
        replaceTMap(root);
        normalize(root, args.length > 1 ? Path.of(args[1]) : null);
        codeUpdates(root);
        refusals();
        mapperRefusals();
        flagRefusals(root);
        System.out.println("PASS: Spark Batch graph planning, physical/ordinary rows, exact schema, XMI, and failure isolation");
    }

    private static void insert(Path root, boolean physical) throws Exception {
        var label = physical ? "insert" : "insert-flow";
        var original = fixture(physical, false);
        var before = root.resolve(label + "-before.item");
        save(before, original);
        byte[] beforeBytes = Files.readAllBytes(before);
        original = load(before);
        var originalEdge = edge(original, 1);
        var plan = plan(original, INSERT);
        equal(Json.parse(plan.diff()), Json.parse(INSERT_DIFF));
        var saved = savePlan(root, label, INSERT, plan);

        assertIntact(original, before, beforeBytes);
        equal(saved.getNode().size(), 5);
        equal(saved.getConnection().size(), 3);
        for (int i = 0; i < original.getNode().size(); i++) same(node(saved, i), node(original, i));
        same(edge(saved, 0), edge(original, 0));
        var incoming = EcoreUtil.copy(originalEdge);
        incoming.setTarget("tJava_2");
        same(edge(saved, 1), incoming);
        var outgoing = edge(saved, 2);
        equal(List.of(outgoing.getSource(), outgoing.getTarget(), outgoing.getConnectorName(), outgoing.getMetaname(),
            outgoing.getLabel(), tech(outgoing)), List.of("tJava_2", "sink_1", "FLOW", "tJava_2", "patchedRows", "patchedRows"));
        equal(outgoing.isSetOutputId(), false);
        equal(outgoing.isSetOffsetLabelX(), false);
        var java = node(saved, 4);
        assertJava(java, 220, 240, table(node(original, 0), physical ? "OUTPUT_1" : "FLOW"));
        assertOtherLayout(original, saved);

        // A caller editing its plan, including mutable EByteArray values, must never edit the pinned before model.
        ((ColumnType) table(node(plan.expected(), 4), "FLOW").getColumn().getFirst()).setLength(2);
        ((ColumnType) table(node(plan.expected(), 0), physical ? "OUTPUT_1" : "FLOW").getColumn().getFirst()).setLength(3);
        plan.expected().getScreenshot()[0] = 9;
        equal(original.getScreenshot()[0], (byte) 4);
        equal(column(table(node(original, 0), physical ? "OUTPUT_1" : "FLOW")).getLength(), 24);
        assertIntact(original, before, beforeBytes);
        System.out.println("PASS: " + label + "; before/after .item + request/diff JSON at " + root);
    }

    private static void replace(Path root, boolean physicalUpstream) throws Exception {
        var label = physicalUpstream ? "replace-physical-upstream" : "replace";
        var original = fixture(physicalUpstream, true);
        var before = root.resolve(label + "-before.item");
        save(before, original);
        byte[] beforeBytes = Files.readAllBytes(before);
        original = load(before);
        var definition = definition();
        var originalDefinition = EcoreUtil.copy(definition);
        var plan = SparkBatchGraph.plan(original, request(REPLACE), SparkBatchGraphTest::nativeJava, n -> definition);
        equal(Json.parse(plan.diff()), Json.parse(REPLACE_DIFF));
        var saved = savePlan(root, label, REPLACE, plan);

        same(definition, originalDefinition);
        assertIntact(original, before, beforeBytes);
        equal(saved.getNode().size(), 5);
        equal(saved.getConnection().size(), 3);
        for (int i : List.of(0, 2, 3, 4)) same(node(saved, i), node(original, i));
        same(edge(saved, 0), edge(original, 0));
        var incoming = EcoreUtil.copy(edge(original, 1));
        incoming.setTarget("tJava_2");
        same(edge(saved, 1), incoming);
        var outgoing = EcoreUtil.copy(edge(original, 2));
        outgoing.setSource("tJava_2");
        outgoing.setConnectorName("FLOW");
        outgoing.setMetaname("tJava_2");
        outgoing.unsetOutputId();
        same(edge(saved, 2), outgoing);
        assertJava(node(saved, 1), 222, 170, table(node(original, 1), "OUTPUT_1"));
        equal(column(table(node(saved, 1), "FLOW")).getName(), "emittedAt");
        equal(column(table(node(saved, 0), physicalUpstream ? "OUTPUT_1" : "FLOW")).getName(), "amount");
        equal(node(saved, 1).getOffsetLabelX(), -8);
        assertOtherLayout(original, saved);
        System.out.println("PASS: " + label + "; different input/output schemas, boundary identities preserved");
    }

    private static void replaceTMap(Path root) throws Exception {
        String label = "replace-tmap";
        var before = root.resolve(label + "-before.item");
        save(before, mapperFixture());
        byte[] beforeBytes = Files.readAllBytes(before);
        var original = load(before);
        var result = plan(original, REPLACE);
        equal(Json.parse(result.diff()), Json.parse(REPLACE_DIFF));
        var after = savePlan(root, label, REPLACE, result);
        assertIntact(original, before, beforeBytes);
        equal(after.getNode().size(), original.getNode().size());
        equal(after.getConnection().size(), original.getConnection().size());
        for (int i = 0; i < original.getNode().size(); i++) if (i != 1) same(node(after, i), node(original, i));
        for (int i = 0; i < original.getConnection().size(); i++) if (i != 1 && i != 2) same(edge(after, i), edge(original, i));
        var incoming = EcoreUtil.copy(edge(original, 1));
        incoming.setTarget("tJava_2");
        same(edge(after, 1), incoming);
        var outgoing = EcoreUtil.copy(edge(original, 2));
        outgoing.setSource("tJava_2");
        outgoing.setConnectorName("FLOW");
        outgoing.setMetaname("tJava_2");
        outgoing.unsetOutputId();
        same(edge(after, 2), outgoing);
        assertJava(node(after, 1), 222, 170, table(node(original, 1), "OUTPUT_1"));
        assertOtherLayout(original, after);
        var upstream = mapper(node(after, 0));
        var downstream = mapper(node(after, 2));
        equal(upstream.getInputTables().getFirst().getName(), "sourceRows");
        equal(upstream.getOutputTables().getFirst().getMapperTableEntries().size(), 7);
        equal(downstream.getInputTables().getFirst().getName(), "madeRows");
        equal(downstream.getInputTables().getFirst().getMapperTableEntries().size(), 7);
        equal(downstream.getOutputTables().getFirst().getExpressionFilter(), "madeRows.emittedAt != null");
        equal(downstream.getVarTables().getFirst().getMapperTableEntries().getFirst().getExpression(), "madeRows.batchNumber + 1");
        equal(downstream.getOutputTables().getFirst().getMapperTableEntries().getFirst().getExpression(), "madeRows.emittedAt");
        equal(column(table(node(after, 0), "FLOW")).getName(), "amount");
        equal(column(table(node(after, 1), "FLOW")).getName(), "emittedAt");
        mapper(node(result.expected(), 2)).getOutputTables().getFirst().setExpressionFilter("false");
        assertIntact(original, before, beforeBytes);
        System.out.println("PASS: replace-tmap XMI; two native tMaps, 7 different input/output columns, bindings, expressions, filters and layout");
    }

    private static void normalize(Path root, Path legacyInsertAfter) throws Exception {
        var before = root.resolve("normalize-before.item");
        if (legacyInsertAfter != null) {
            Files.copy(legacyInsertAfter, before, StandardCopyOption.REPLACE_EXISTING);
        } else {
            // Re-create the shipped .102 regression from our normalized physical insertion fixture.
            var broken = load(root.resolve("insert-after.item"));
            setTestFlags(node(broken, 4), "true");
            save(before, broken);
        }
        byte[] beforeBytes = Files.readAllBytes(before);
        var original = load(before);
        assertFlags(node(original, 4), "true");
        var plan = normalizePlan(original);
        equal(Json.parse(plan.diff()), Json.parse(NORMALIZE_DIFF));
        var after = savePlan(root, "normalize", NORMALIZE, plan);
        var wanted = EcoreUtil.copy(original);
        setTestFlags(node(wanted, 4), "false");
        same(after, wanted); // A change to anything but these three values fails the whole-design check.
        assertIntact(original, before, beforeBytes);
        rejectCode(after, NORMALIZE, "spark-java-flags-already-normalized");

        var differingSchemas = load(root.resolve("replace-tmap-after.item"));
        var java = node(differingSchemas, 1);
        equal(column(table(node(differingSchemas, 0), "FLOW")).getName(), "amount");
        equal(column(table(java, "FLOW")).getName(), "emittedAt");
        parameter(java.getElementParameter(), "START").setValue("true");
        parameter(java.getElementParameter(), "CODE").setValue("int existing = 7;");
        java.getElementParameter().add(param("LABEL", "TEXT", "Keep this label"));
        for (int i : List.of(0, 1, 2)) {
            var params = node(differingSchemas, i).getElementParameter();
            params.remove(parameter(params, "ACTIVATE")); // Absent ACTIVATE is the native active default.
        }
        edge(differingSchemas, 1).getElementParameter().add(param("ACTIVATE", "CHECK", "true"));
        var wantedDifferent = EcoreUtil.copy(differingSchemas);
        setTestFlags(node(wantedDifferent, 1), "false");
        same(normalizePlan(differingSchemas).expected(), wantedDifferent);
        equal(parameter(java.getElementParameter(), "START").getValue(), "true");
        System.out.println("PASS: normalize XMI, exact three-parameter delta, no-op refusal, differing schemas and CODE/LABEL preservation");
    }

    private static SparkBatchGraph.Plan normalizePlan(ProcessType process) throws Exception {
        return SparkBatchGraph.plan(process, request(NORMALIZE));
    }

    private static void codeUpdates(Path root) throws Exception {
        var fixture = load(root.resolve("insert-after.item"));
        var java1 = node(fixture, 2);
        java1.getElementParameter().add(param("CODE", "MEMO_EDITOR_JAVA", BEFORE_CODE_1));
        java1.getElementParameter().add(param("CLASS_CODE", "MEMO_EDITOR_JAVA", "// keep first class"));
        java1.getElementParameter().add(param("LABEL", "TEXT", "Keep first label"));
        var before = root.resolve("code-before.item");
        save(before, fixture);
        byte[] beforeBytes = Files.readAllBytes(before);
        var original = load(before);
        equal(parameter(node(original, 2).getElementParameter(), "CODE").getValue(), BEFORE_CODE_1);
        String operation = codeOperation(codeUpdate("tJava_2", AFTER_CODE_2) + "," + codeUpdate("tJava_1", AFTER_CODE_1));
        var preview = SparkBatchGraph.plan(original, request(operation));
        equal(Json.parse(preview.diff()), Json.parse(CODE_DIFF));
        var appliedRequest = EditJobGraph.parse(payload(operation).replace("\"ops\":", "\"dryRun\":false,\"confirm\":true,"
            + "\"expectedRevision\":" + quote("7".repeat(64)) + ",\"ops\":"));
        var apply = SparkBatchGraph.plan(original, appliedRequest);
        equal(preview.diff(), apply.diff());
        var after = savePlan(root, "code", operation, apply);
        var wanted = EcoreUtil.copy(original);
        paramValue(node(wanted, 2), "CODE", AFTER_CODE_1);
        paramValue(node(wanted, 4), "CODE", AFTER_CODE_2);
        same(after, wanted); // Full independent XMI reread, not just string inspection of the two edits.
        same(preview.expected(), wanted);
        assertIntact(original, before, beforeBytes);
        codeRefusals(original);
        System.out.println("PASS: ordered code-only XMI batch with exact CRLF/unicode/digests, no secret echo, and atomic refusals");
    }

    private static void codeRefusals(ProcessType original) throws Exception {
        var process = EcoreUtil.copy(original);
        String first = codeUpdate("tJava_2", AFTER_CODE_2);
        String next = codeUpdate("tJava_1", AFTER_CODE_1);
        String bad = "synthetic-input-must-not-leak";
        rejectCode(process, codeOperation(""), "spark-java-code-invalid-request");
        rejectCode(process, codeOperation(String.join(",", java.util.Collections.nCopies(65, first))),
            "spark-java-code-invalid-request");
        rejectCode(process, codeOperation(first + "," + quote(bad)), "spark-java-code-invalid-request");
        rejectCode(process, codeOperation(first).replace("\"updates\"", "\"unknownField\""), "spark-java-code-invalid-request");
        rejectCode(process, codeOperation(first + ",{\"node\":\"tJava_1\",\"code\":" + quote(bad) + ",\"field\":\"CLASS_CODE\"}"),
            "spark-java-code-invalid-request");
        rejectCode(process, codeOperation(first).replace("\"expectedVersion\":\"0.1\",", ""), "spark-java-code-invalid-request");
        rejectCode(process, codeOperation(first + "," + first), "spark-java-code-target-invalid");
        rejectCode(process, codeOperation(first + "," + codeUpdate("TJava_2", AFTER_CODE_1)), "spark-java-code-target-invalid");
        rejectCode(process, codeOperation(first + "," + codeUpdate("sink_1", AFTER_CODE_1)), "spark-java-code-target-invalid");
        rejectCode(process, codeOperation(first + "," + codeUpdate("missing", AFTER_CODE_1)), "spark-java-code-target-invalid");
        rejectCode(process, codeOperation(first + "," + codeUpdate(bad + "!", AFTER_CODE_1)), "spark-java-code-target-invalid");
        for (String invalid : List.of("", " \r\n\t", "\u00a0", bad + (char) 0, bad + (char) 0xfffe,
                bad + (char) 0xd800, bad + (char) 0xdc00))
            rejectCode(process, codeOperation(first + "," + codeUpdate("tJava_1", invalid)), "spark-java-code-value-invalid");
        rejectCode(process, codeOperation(first + ",{\"node\":\"tJava_1\",\"code\":null}"), "spark-java-code-value-invalid");
        rejectCode(process, codeOperation(first + "," + codeUpdate("tJava_1", BEFORE_CODE_1)), "spark-java-code-unchanged");
        var java1 = node(process, 2);
        var params = java1.getElementParameter();
        var code = parameter(params, "CODE");
        code.setField("MEMO");
        rejectCode(process, codeOperation(first + "," + next), "spark-java-code-parameter-invalid");
        code.setField("MEMO_EDITOR_JAVA");
        params.add(EcoreUtil.copy(code));
        rejectCode(process, codeOperation(first + "," + next), "spark-java-code-parameter-invalid");
        params.removeLast();
        code.setName("code");
        rejectCode(process, codeOperation(first + "," + next), "spark-java-code-parameter-invalid");
        code.setName("CODE");
        code.setValue(null);
        rejectCode(process, codeOperation(first + "," + next), "spark-java-code-parameter-invalid");
        code.setValue("");
        var populated = SparkBatchGraph.plan(process, request(codeOperation(next))).expected();
        equal(parameter(node(populated, 2).getElementParameter(), "CODE").getValue(), AFTER_CODE_1);
        equal(code.getValue(), "");
        var ambiguous = EcoreUtil.copy(java1);
        paramValue(ambiguous, "UNIQUE_NAME", "TJava_1");
        process.getNode().add(ambiguous);
        rejectCode(process, codeOperation(first + "," + next), "spark-java-code-target-invalid");
    }

    private static String codeOperation(String updates) {
        return "{\"op\":\"setSparkJavaCode\",\"expectedVersion\":\"0.1\",\"updates\":[" + updates + "]}";
    }

    private static String codeUpdate(String node, String code) {
        return "{\"node\":" + quote(node) + ",\"code\":" + quote(code) + "}";
    }

    private static void flagRefusals(Path root) throws Exception {
        for (String label : List.of("insert", "insert-flow", "replace", "replace-physical-upstream", "replace-tmap")) {
            boolean insert = label.startsWith("insert");
            String operation = insert ? INSERT : REPLACE;
            var before = load(root.resolve(label + "-before.item"));
            for (int i : insert ? List.of(0, 1) : List.of(0, 2, 1)) {
                var endpoint = node(before, i);
                paramValue(endpoint, "ACTIVATE", "false");
                rejectCode(before, operation, "spark-java-inactive-path");
                paramValue(endpoint, "ACTIVATE", "true");
            }
            for (int i : insert ? List.of(1) : List.of(1, 2)) {
                var active = param("ACTIVATE", "CHECK", "false");
                edge(before, i).getElementParameter().add(active);
                rejectCode(before, operation, "spark-java-inactive-path");
                edge(before, i).getElementParameter().remove(active);
            }
            var affectedEdge = edge(before, insert ? 1 : 2);
            affectedEdge.unsetLineStyle();
            rejectCode(before, operation, "spark-java-main-path-required");
            affectedEdge.setLineStyle(3);
            rejectCode(before, operation, "spark-java-main-path-required");
            affectedEdge.setLineStyle(0);
            var original = EcoreUtil.copy(before);
            refuseCode(() -> SparkBatchGraph.plan(before, request(operation), (id, x, y) -> {
                var invalid = nativeJava(id, x, y);
                parameter(invalid.getElementParameter(), "END_OF_FLOW").setField("TEXT");
                return invalid;
            }, n -> definition()), "spark-java-invalid-flags");
            same(before, original);
        }
        var before = load(root.resolve("normalize-before.item"));
        var java = node(before, 4);
        var params = java.getElementParameter();
        var flag = parameter(params, "START");
        flag.setValue("unknown");
        rejectCode(before, NORMALIZE, "spark-java-invalid-flags");
        flag.setValue("true");
        params.add(EcoreUtil.copy(flag));
        rejectCode(before, NORMALIZE, "spark-java-invalid-flags");
        params.removeLast();
        int flagIndex = params.indexOf(flag);
        params.remove(flag);
        rejectCode(before, NORMALIZE, "spark-java-invalid-flags");
        params.add(flagIndex, flag);
        paramValue(java, "ACTIVATE", "false");
        rejectCode(before, NORMALIZE, "spark-java-inactive-path");
        paramValue(java, "ACTIVATE", "true");
        paramValue(node(before, 0), "ACTIVATE", "false");
        rejectCode(before, NORMALIZE, "spark-java-inactive-path");
        paramValue(node(before, 0), "ACTIVATE", "true");
        params.add(param("ACTIVATE", "CHECK", "true"));
        rejectCode(before, NORMALIZE, "spark-java-inactive-path");
        params.removeLast();
        edge(before, 2).getElementParameter().add(param("ACTIVATE", "CHECK", "false"));
        rejectCode(before, NORMALIZE, "spark-java-inactive-path");
        edge(before, 2).getElementParameter().removeLast();
        edge(before, 2).unsetLineStyle();
        rejectCode(before, NORMALIZE, "spark-java-main-path-required");
        edge(before, 2).setLineStyle(0);
        edge(before, 2).setConnectorName("LOOKUP");
        rejectCode(before, NORMALIZE, "spark-java-main-path-required");
        edge(before, 2).setConnectorName("FLOW");
        var extra = addEdge(before, "tJava_2", "other_1", "SUBJOB_OK", "tJava_2", "triggered");
        rejectCode(before, NORMALIZE, "spark-java-main-path-required");
        before.getConnection().remove(extra);
        var subjob = EMF.createSubjobType();
        subjob.getElementParameter().add(param("UNIQUE_NAME", "TEXT", "tJava_2"));
        before.getSubjob().add(subjob);
        rejectCode(before, NORMALIZE, "spark-java-main-path-required");
        before.getSubjob().remove(subjob);
        java.setComponentName("tLogRow");
        rejectCode(before, NORMALIZE, "spark-java-main-path-required");
        System.out.println("PASS: five creation variants refuse inactive/ambiguous main paths and malformed provider flags; normalize fails closed");
    }

    private static void paramValue(NodeType node, String name, String value) {
        parameter(node.getElementParameter(), name).setValue(value);
    }

    private static void setTestFlags(NodeType node, String value) {
        for (String flag : INTERMEDIATE_FLAGS) paramValue(node, flag, value);
    }

    private static void refusals() throws Exception {
        var p = fixture(false, false);
        reject(p, INSERT + "," + REPLACE, "one at a time");
        reject(p, INSERT.replace("\"patchedRows\"", "\"READROWS\""), "collision");
        reject(p, INSERT.replace("\"patchedRows\"", "\"TJava_2\""), "collision");
        reject(p, INSERT.replace("\"column\":11,\"row\":12", "\"column\":8,\"row\":4"), "occupied");
        reject(p, INSERT.replace("\"label\":\"readRows\"", "\"label\":\"READROWS\""), "exact");
        edge(p, 1).setConnectorName("LOOKUP");
        reject(p, INSERT, "connector");
        edge(p, 1).setConnectorName("FLOW");
        edge(p, 1).setMetaname("wrongTable");
        reject(p, INSERT, "schema");
        edge(p, 1).setMetaname("priced");
        table(node(p, 0), "FLOW").setName("priced");
        node(p, 0).getMetadata().add(EcoreUtil.copy(table(node(p, 0), "FLOW")));
        reject(p, INSERT, "schema");
        node(p, 0).getMetadata().removeLast();
        p.getConnection().add(EcoreUtil.copy(edge(p, 1)));
        reject(p, INSERT, "ambiguous");
        p.getConnection().removeLast();
        node(p, 1).getElementParameter().add(param("SQL_QUERY", "MEMO_SQL", "\"SELECT * FROM readRows\""));
        reject(p, INSERT, "reference");
        node(p, 1).getElementParameter().removeLast();
        node(p, 1).setStringData("<opaque/>");
        reject(p, INSERT, "opaque");
        node(p, 1).setStringData(null);
        refuse(p, () -> SparkBatchGraph.plan(p, request(INSERT), (id, x, y) -> {
            var java = nativeJava(id, x, y);
            java.getElementParameter().add(param("IMPORT", "MEMO_EDITOR_IMPORT", "import java.util.List;"));
            return java;
        }, n -> null), "executable");
        refuse(p, () -> SparkBatchGraph.plan(p, request(INSERT), (id, x, y) -> {
            var java = nativeJava(id, x, y);
            parameter(java.getElementParameter(), "CODE").setValue("// " + "\\" + "u000a sneaky();");
            return java;
        }, n -> null), "executable");

        var r = fixture(false, true);
        refuse(r, () -> SparkBatchGraph.plan(r, request(REPLACE), SparkBatchGraphTest::nativeJava, n -> null), "Joblet");
        var badDefinition = definition();
        port(badDefinition, true, "INPUT_2");
        refuse(r, () -> SparkBatchGraph.plan(r, request(REPLACE), SparkBatchGraphTest::nativeJava, n -> badDefinition), "ports");
        var extra = addEdge(r, "NativePiece_1", "other_1", "SUBJOB_OK", "unrelated", "triggerRef");
        reject(r, REPLACE, "one incoming and one outgoing");
        r.getConnection().remove(extra);
        table(node(r, 1), "FLOW").getColumn().clear();
        table(node(r, 1), "FLOW").getColumn().add(column("amount", "id_Long", 2));
        reject(r, REPLACE, "input schema");
        table(node(r, 1), "FLOW").getColumn().clear();
        table(node(r, 1), "FLOW").getColumn().addAll(EcoreUtil.copyAll(table(node(r, 0), "FLOW").getColumn()));
        node(r, 2).getElementParameter().add(param("CODE", "MEMO_JAVA", "globalMap.get(\"NativePiece_1_NB_LINE\")"));
        reject(r, REPLACE, "reference");
        node(r, 2).getElementParameter().removeLast();
        var opaque = (org.talend.designer.mapper.model.emf.mapper.MapperData) node(r, 4).getNodeData();
        opaque.getOutputTables().getFirst().setName("NativePiece_1");
        reject(r, REPLACE, "reference");
        opaque.getOutputTables().getFirst().setName("otherRows");
        ((org.talend.designer.core.model.utils.emf.talendfile.SubjobType) r.getSubjob().getFirst())
            .getElementParameter().add(param("ROOT", "TEXT", "NativePiece_1"));
        reject(r, REPLACE, "reference");
    }

    private static void mapperRefusals() throws Exception {
        var process = mapperFixture();
        var target = node(process, 2);
        var model = mapper(target);
        var input = model.getInputTables().getFirst();
        var entries = input.getMapperTableEntries();
        var entry = entries.getFirst();
        entry.setType(null);
        entry.setNullable(false);
        plan(process, REPLACE); // The generated EMF default is unset, not an asserted nonnullable type.
        entries.clear();
        plan(process, REPLACE); // Native input entries can be absent, with schema coming from the incoming row.
        entries.add(entry);
        plan(process, REPLACE); // A supplied subset still has to resolve to exact, distinct columns.
        entry.setType("id_String");
        rejectCode(process, REPLACE, "downstream-tmap-input-schema-mismatch");
        entry.setType(null);
        entry.setName("EmittedAt");
        rejectCode(process, REPLACE, "downstream-tmap-input-schema-mismatch");
        entry.setName("emittedAt");
        entries.add(EcoreUtil.copy(entry));
        rejectCode(process, REPLACE, "downstream-tmap-input-schema-mismatch");
        entries.removeLast();
        var nullability = MapperFactory.eINSTANCE.createMapperTableEntry();
        nullability.setName("batchNumber");
        nullability.setNullable(true);
        entries.add(nullability);
        rejectCode(process, REPLACE, "downstream-tmap-input-schema-mismatch");
        entries.removeLast();

        input.setName("MadeRows");
        rejectCode(process, REPLACE, "downstream-tmap-input-binding-mismatch");
        input.setName("madeRows");
        model.getInputTables().add(EcoreUtil.copy(input));
        rejectCode(process, REPLACE, "downstream-tmap-input-binding-mismatch");
        model.getInputTables().removeLast();
        var unexpected = addEdge(process, "rawSource_1", "SINK_1", "LOOKUP", "rawSource_1", "extraInput");
        rejectCode(process, REPLACE, "downstream-tmap-input-edge-ambiguous");
        process.getConnection().remove(unexpected);
        var insertion = INSERT.replace("source_1", "NativePiece_1").replace("readRows", "madeRows");

        target.setStringData("must-not-leak");
        rejectCode(process, REPLACE, "downstream-opaque-model");
        target.setStringData(null);
        target.setBinaryData(new byte[] {1});
        rejectCode(process, REPLACE, "downstream-opaque-model");
        target.setBinaryData(new byte[0]);
        target.setNodeData(XmlmapFactory.eINSTANCE.createXmlMapData());
        rejectCode(process, REPLACE, "downstream-tmap-unknown-model");
        target.setNodeData(null);
        rejectCode(process, REPLACE, "downstream-tmap-unknown-model");
        var inserted = plan(process, insertion).expected();
        equal(node(inserted, inserted.getNode().size() - 1).getComponentName(), "tJava");
        equal(edge(inserted, 2).getTarget(), "tJava_2");
        equal(edge(inserted, inserted.getConnection().size() - 1).getTarget(), "sink_1");
        target.setNodeData(model);
        reject(process, insertion, "affected downstream node has an opaque component model: sink_1");
        target.setComponentName("tLogRow");
        rejectCode(process, REPLACE, "downstream-opaque-model");
        target.setComponentName("tMap");

        var output = model.getOutputTables().getFirst();
        output.setExpressionFilter("NativePiece_1_NB_LINE != 0 /* must-not-leak */");
        rejectCode(process, REPLACE, "removed-node-reference");
        output.setExpressionFilter("madeRows.emittedAt != null");
        output.getMapperTableEntries().getFirst().setExpression("NativePiece_1.emittedAt");
        rejectCode(process, REPLACE, "removed-node-reference");
        output.getMapperTableEntries().getFirst().setExpression("madeRows.emittedAt");
        var variable = model.getVarTables().getFirst().getMapperTableEntries().getFirst();
        variable.setExpression("globalMap.get(\"NativePiece_1_NB_LINE\")");
        rejectCode(process, REPLACE, "removed-node-reference");
        variable.setExpression("globalMap.get(\"" + "\\" + "u004eativePiece_1_NB_LINE\")");
        rejectCode(process, REPLACE, "removed-node-reference");
        variable.setExpression("madeRows.batchNumber + 1");
        input.setExpressionFilter("NativePiece_1.emittedAt != null");
        rejectCode(process, REPLACE, "removed-node-reference");
        input.setExpressionFilter(null);

        var resources = new ResourceSetImpl() {
            @Override
            public Resource getResource(URI uri, boolean loadOnDemand) {
                throw new AssertionError("an unresolved mapper proxy must not be resolved");
            }
        };
        var resource = new TalendXMIResource(URI.createURI("memory:/mapper.item"));
        resources.getResources().add(resource);
        resource.getContents().add(process);
        URI missing = URI.createURI("memory:/missing.item#proxy");
        ((InternalEObject) entry).eSetProxyURI(missing);
        refuseCode(() -> SparkBatchGraph.checkMapperProxies(target), "downstream-tmap-unresolved-proxy");
        rejectCode(process, REPLACE, "downstream-tmap-unresolved-proxy");
        equal(((InternalEObject) entry).eProxyURI(), missing);
        target.setComponentName("tLogRow");
        SparkBatchGraph.checkMapperProxies(target); // Save precheck must not inspect non-tMap models.
        System.out.println("PASS: tMap-only replacement guards, optional entries, exact safe reason codes, and unresolved proxies");
    }

    private static void rejectCode(ProcessType process, String op, String reason) throws Exception {
        var before = EcoreUtil.copy(process);
        refuseCode(() -> plan(process, op), reason);
        same(process, before);
    }

    private static void refuseCode(Action action, String reason) throws Exception {
        try {
            action.run();
        } catch (SparkBatchGraph.Refusal ex) {
            equal(ex.reason(), reason);
            equal(ex.getMessage(), reason);
            return;
        }
        throw new AssertionError("expected refusal code: " + reason);
    }

    private static SparkBatchGraph.Plan plan(ProcessType process, String op) throws Exception {
        return SparkBatchGraph.plan(process, request(op), SparkBatchGraphTest::nativeJava,
            n -> "NativePiece".equals(n.getComponentName()) ? definition() : null);
    }

    private static void reject(ProcessType process, String op, String reason) throws Exception {
        refuse(process, () -> plan(process, op), reason);
    }

    private static void refuse(ProcessType process, Action action, String reason) throws Exception {
        var before = EcoreUtil.copy(process);
        try {
            action.run();
        } catch (IllegalArgumentException ex) {
            if (!ex.getMessage().contains(reason)) throw ex;
            same(process, before);
            return;
        }
        throw new AssertionError("expected refusal: " + reason);
    }

    private static String payload(String op) {
        return "{\"project\":\"TEST\",\"item\":\"_spark\",\"grid\":20,\"ops\":[" + op.strip() + "]}\n";
    }

    private static EditJobGraph.Request request(String op) { return EditJobGraph.parse(payload(op)); }

    private static ProcessType fixture(boolean physical, boolean replace) {
        var p = EMF.createProcessType();
        p.setFramework("Spark");
        p.setJobType("Big_Data_Batch");
        p.setScreenshot(new byte[] {4, 8});
        p.setDescription("Synthetic Spark graph");
        var up = node(p, "source_1", physical ? "NativeUpstream" : "tFixedFlowInput", 160, 80);
        String out = physical ? "OUTPUT_1" : "FLOW";
        String meta = physical ? "OUTPUT_1" : "priced";
        var upstream = table(up, out, meta, column("amount", "id_BigDecimal", 24), column("currency", "id_String", 3));
        if (physical) up.getElementParameter().add(param("FAMILY", "TEXT", "Spark Joblets"));
        if (replace) {
            var old = node(p, "NativePiece_1", "NativePiece", 222, 170);
            old.setOffsetLabelX(-8);
            old.getElementParameter().add(param("FAMILY", "TEXT", "Spark Joblets"));
            old.getElementParameter().add(param("PROCESS_TYPE_VERSION", "CLOSED_LIST", "Latest"));
            var in = EcoreUtil.copy(upstream);
            in.setConnector("FLOW");
            in.setName("NativePiece_1");
            old.getMetadata().add(in);
            table(old, "OUTPUT_1", "OUTPUT_1", column("emittedAt", "id_Date", -1));
        }
        node(p, "sink_1", "tLogRow", 500, 300);
        node(p, "tJava_1", "tJava", 160, 360);
        var unrelated = node(p, "other_1", "tMap", 360, 360);
        var opaque = MapperFactory.eINSTANCE.createMapperData();
        var table = MapperFactory.eINSTANCE.createOutputTable();
        table.setName("otherRows");
        opaque.getOutputTables().add(table);
        unrelated.setNodeData(opaque);
        addEdge(p, "tJava_1", "other_1", "FLOW", "tJava_1", "unrelatedRows");
        var in = addEdge(p, "source_1", replace ? "NativePiece_1" : "sink_1", out, meta, "readRows");
        in.setOffsetLabelX(19);
        if (physical) {
            in.setOutputId(1);
            in.getElementParameter().clear(); // Native legacy physical edge without an explicit technical name.
        }
        if (replace) {
            var old = addEdge(p, "NativePiece_1", "sink_1", "OUTPUT_1", "OUTPUT_1", "madeRows");
            old.setOutputId(1);
            old.setOffsetLabelX(4);
        }
        var sub = EMF.createSubjobType();
        sub.getElementParameter().add(param("UNIQUE_NAME", "TEXT", "source_1"));
        p.getSubjob().add(sub);
        var note = EMF.createNoteType();
        note.setPosX(701);
        note.setPosY(201);
        note.setText("Keep this annotation");
        p.getNote().add(note);
        return p;
    }

    private static ProcessType mapperFixture() {
        var process = fixture(false, true);
        var upstream = node(process, 0);
        var downstream = node(process, 2);
        upstream.setComponentName("tMap");
        downstream.setComponentName("tMap");
        downstream.setOffsetLabelY(-10);
        downstream.setSizeX(70);
        downstream.setSizeY(55);
        downstream.setBinaryData(new byte[0]);
        var inputColumns = new ColumnType[] {
            column("amount", "id_BigDecimal", 24), column("currency", "id_String", 3), column("units", "id_Integer", -1),
            column("region", "id_String", 8), column("readAt", "id_Date", -1), column("pending", "id_Boolean", -1),
            column("product", "id_String", 20)
        };
        var outputColumns = new ColumnType[] {
            column("emittedAt", "id_Date", -1), column("batchNumber", "id_Long", -1), column("payment", "id_BigDecimal", 32),
            column("category", "id_String", 40), column("successful", "id_Boolean", -1), column("rate", "id_Double", -1),
            column("description", "id_String", 80)
        };
        outputColumns[0].setNullable(true);
        replaceColumns(table(upstream, "FLOW"), inputColumns);
        replaceColumns(table(node(process, 1), "FLOW"), inputColumns);
        replaceColumns(table(node(process, 1), "OUTPUT_1"), outputColumns);
        table(upstream, "FLOW").setName("readRows");
        edge(process, 1).setMetaname("readRows");
        table(downstream, "FLOW", "publishedRows");
        replaceColumns(table(downstream, "FLOW"), outputColumns);
        upstream.setNodeData(mapperFixture("sourceRows", "readRows", inputColumns, "sourceRows.amount != null"));
        downstream.setNodeData(mapperFixture("madeRows", "publishedRows", outputColumns, "madeRows.emittedAt != null"));
        var source = node(process, "rawSource_1", "tFixedFlowInput", 40, 80);
        table(source, "FLOW", "rawSource_1");
        replaceColumns(table(source, "FLOW"), inputColumns);
        addEdge(process, "rawSource_1", "source_1", "FLOW", "rawSource_1", "sourceRows");
        node(process, "finalSink_1", "tLogRow", 680, 300);
        addEdge(process, "sink_1", "finalSink_1", "FLOW", "publishedRows", "publishedRows");
        return process;
    }

    private static void replaceColumns(MetadataType table, ColumnType[] columns) {
        table.getColumn().clear();
        table.getColumn().addAll(EcoreUtil.copyAll(List.of(columns)));
    }

    private static MapperData mapperFixture(String inputName, String outputName, ColumnType[] columns, String filter) {
        var factory = MapperFactory.eINSTANCE;
        var mapper = factory.createMapperData();
        var input = factory.createInputTable();
        input.setName(inputName);
        input.setId("ui_input_" + inputName);
        input.setMinimized(true);
        mapper.getInputTables().add(input);
        var output = factory.createOutputTable();
        output.setName(outputName);
        output.setId("ui_output_" + outputName);
        output.setActivateExpressionFilter(true);
        output.setExpressionFilter(filter);
        mapper.getOutputTables().add(output);
        for (ColumnType col : columns) {
            var entry = factory.createMapperTableEntry();
            entry.setName(col.getName());
            entry.setType(col.getType());
            entry.setNullable(col.isNullable());
            input.getMapperTableEntries().add(entry);
            var out = EcoreUtil.copy(entry);
            out.setExpression(inputName + "." + col.getName());
            output.getMapperTableEntries().add(out);
        }
        var vars = factory.createVarTable();
        vars.setName("Var");
        var entry = factory.createMapperTableEntry();
        entry.setName("nextNumber");
        entry.setType("id_Long");
        entry.setExpression("madeRows".equals(inputName) ? "madeRows.batchNumber + 1" : "sourceRows.units + 1");
        vars.getMapperTableEntries().add(entry);
        mapper.getVarTables().add(vars);
        var ui = factory.createUiProperties();
        ui.setShellMaximized(true);
        mapper.setUiProperties(ui);
        return mapper;
    }

    private static MapperData mapper(NodeType node) { return (MapperData) node.getNodeData(); }

    private static JobletProcess definition() {
        var joblet = JobletFactory.eINSTANCE.createJobletProcess();
        port(joblet, true, "INPUT_1");
        port(joblet, false, "OUTPUT_1");
        return joblet;
    }

    private static void port(JobletProcess definition, boolean input, String id) {
        var port = JobletFactory.eINSTANCE.createJobletNode();
        port.setComponentName(input ? "INPUT" : "OUTPUT");
        port.setInput(input);
        port.getElementParameter().add(param("UNIQUE_NAME", "TEXT", id));
        definition.getJobletNodes().add(port);
    }

    private static NodeType nativeJava(String id, int x, int y) {
        var java = node(EMF.createProcessType(), id, "tJava", x, y);
        java.getElementParameter().add(param("CODE", "MEMO_EDITOR_JAVA", "// provider default"));
        java.getElementParameter().add(param("CLASS_CODE", "MEMO_EDITOR_JAVA", "// provider default"));
        for (String flag : INTERMEDIATE_FLAGS) java.getElementParameter().add(param(flag, "CHECK", "true"));
        table(java, "FLOW", id);
        return java;
    }

    private static NodeType node(ProcessType p, String id, String component, int x, int y) {
        var n = EMF.createNodeType();
        n.setComponentName(component);
        n.setComponentVersion("0.101");
        n.setPosX(x);
        n.setPosY(y);
        n.getElementParameter().add(param("UNIQUE_NAME", "TEXT", id));
        n.getElementParameter().add(param("ACTIVATE", "CHECK", "true"));
        p.getNode().add(n);
        return n;
    }

    private static MetadataType table(NodeType n, String connector, String name, ColumnType... columns) {
        var m = EMF.createMetadataType();
        m.setConnector(connector);
        m.setName(name);
        m.setLabel(name);
        m.getColumn().addAll(List.of(columns));
        n.getMetadata().add(m);
        return m;
    }

    private static ColumnType column(String name, String type, int length) {
        var c = EMF.createColumnType();
        c.setName(name);
        c.setType(type);
        c.setLength(length);
        c.setPrecision(7);
        c.setNullable(false);
        c.setKey(true);
        c.setUsefulColumn(true);
        c.setPattern("\"yyyy-MM-dd HH:mm:ss.SSS\"");
        c.setSourceType("NativeSourceType");
        c.setDefaultValue("1");
        c.setOriginalDbColumnName(name.toUpperCase(java.util.Locale.ROOT));
        c.setComment("Keep all facets");
        c.getAdditionalField().put("fixture", "value");
        return c;
    }

    private static ConnectionType addEdge(ProcessType p, String from, String to, String connector, String meta, String label) {
        var e = EMF.createConnectionType();
        e.setSource(from);
        e.setTarget(to);
        e.setConnectorName(connector);
        e.setMetaname(meta);
        e.setLabel(label);
        e.setLineStyle(0);
        e.getElementParameter().add(param("UNIQUE_NAME", "TEXT", label));
        p.getConnection().add(e);
        return e;
    }

    private static void assertJava(NodeType node, int x, int y, MetadataType schema) {
        equal(node.getComponentName(), "tJava");
        equal(node.getPosX(), x);
        equal(node.getPosY(), y);
        equal(parameter(node.getElementParameter(), "UNIQUE_NAME").getValue(), "tJava_2");
        equal(parameter(node.getElementParameter(), "CODE").getValue(), "// provider default");
        equal(parameter(node.getElementParameter(), "CLASS_CODE").getValue(), "// provider default");
        assertFlags(node, "false");
        equal(parameter(node.getElementParameter(), "LABEL"), null);
        equal(node.getMetadata().size(), 1);
        var out = table(node, "FLOW");
        equal(out.getName(), "tJava_2");
        equal(EcoreUtil.equals(out.getColumn(), schema.getColumn()), true);
    }

    private static void assertFlags(NodeType node, String value) {
        for (String name : INTERMEDIATE_FLAGS) {
            var flag = parameter(node.getElementParameter(), name);
            if (flag == null) throw new AssertionError("missing " + name);
            equal(flag.getField(), "CHECK");
            equal(flag.getValue(), value);
        }
    }

    private static void assertOtherLayout(ProcessType original, ProcessType after) {
        equal(after.getDescription(), original.getDescription());
        equal(Arrays.equals(after.getScreenshot(), original.getScreenshot()), true);
        equal(EcoreUtil.equals(original.getSubjob(), after.getSubjob()), true);
        equal(EcoreUtil.equals(original.getNote(), after.getNote()), true);
    }

    private static String tech(ConnectionType edge) { return parameter(edge.getElementParameter(), "UNIQUE_NAME").getValue(); }
    private static NodeType node(ProcessType p, int i) { return (NodeType) p.getNode().get(i); }
    private static ConnectionType edge(ProcessType p, int i) { return (ConnectionType) p.getConnection().get(i); }
    private static ColumnType column(MetadataType table) { return (ColumnType) table.getColumn().getFirst(); }
    private static MetadataType table(NodeType node, String connector) {
        for (Object raw : node.getMetadata()) if (raw instanceof MetadataType m && connector.equals(m.getConnector())) return m;
        throw new AssertionError("missing " + connector);
    }

    private static void assertIntact(ProcessType original, Path before, byte[] bytes) throws Exception {
        equal(Arrays.equals(bytes, Files.readAllBytes(before)), true);
        same(original, load(before));
    }

    private static ProcessType savePlan(Path root, String label, String operation, SparkBatchGraph.Plan plan) throws Exception {
        Files.writeString(root.resolve(label + "-request.json"), payload(operation));
        Files.writeString(root.resolve(label + "-diff.json"), plan.diff() + "\n");
        var after = root.resolve(label + "-after.item");
        save(after, EcoreUtil.copy(plan.expected()));
        var persisted = load(after);
        same(plan.expected(), persisted);
        return persisted;
    }

    private static void save(Path path, ProcessType process) throws Exception {
        var resource = resources().createResource(URI.createFileURI(path.toString()));
        resource.getContents().add(process);
        resource.save(Map.of());
    }

    private static ProcessType load(Path path) {
        var res = resources().getResource(URI.createFileURI(path.toString()), true);
        equal(res.getErrors().size(), 0);
        return (ProcessType) res.getContents().getFirst();
    }

    private static ResourceSetImpl resources() {
        var rs = new ResourceSetImpl();
        rs.getResourceFactoryRegistry().getExtensionToFactoryMap().put("*", (Resource.Factory) TalendXMIResource::new);
        for (var pkg : List.of(TalendFilePackage.eINSTANCE, MapperPackage.eINSTANCE))
            rs.getPackageRegistry().put(pkg.getNsURI(), pkg);
        return rs;
    }

    private static void same(org.eclipse.emf.ecore.EObject actual, org.eclipse.emf.ecore.EObject expected) {
        var equality = new EcoreUtil.EqualityHelper() {
            @Override
            protected boolean equalValues(Object left, Object right) {
                if (left instanceof byte[] a && right instanceof byte[] b) return Arrays.equals(a, b);
                return super.equalValues(left, right);
            }
        };
        if (!equality.equals(actual, expected)) throw new AssertionError("changed native " + actual.eClass().getName() + ": " + actual);
    }

    private static void equal(Object actual, Object expected) {
        if (!Objects.equals(actual, expected)) throw new AssertionError("expected " + expected + ", got " + actual);
    }

    private interface Action { void run() throws Exception; }
}
