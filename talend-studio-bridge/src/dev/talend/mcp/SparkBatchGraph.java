package dev.talend.mcp;

import static dev.talend.mcp.CreateJobGraph.fields;
import static dev.talend.mcp.CreateJobGraph.identifier;
import static dev.talend.mcp.CreateJobGraph.integer;
import static dev.talend.mcp.CreateJobGraph.require;
import static dev.talend.mcp.CreateJobGraph.string;
import static dev.talend.mcp.EditJobGraph.parameter;
import static dev.talend.mcp.EditJobGraph.ref;
import static dev.talend.mcp.McpActivator.param;
import static dev.talend.mcp.McpActivator.quote;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.InternalEObject;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.eclipse.emf.ecore.util.InternalEList;
import org.talend.core.ui.component.ComponentsFactoryProvider;
import org.talend.designer.core.model.utils.emf.talendfile.ColumnType;
import org.talend.designer.core.model.utils.emf.talendfile.ConnectionType;
import org.talend.designer.core.model.utils.emf.talendfile.ElementParameterType;
import org.talend.designer.core.model.utils.emf.talendfile.MetadataType;
import org.talend.designer.core.model.utils.emf.talendfile.NodeType;
import org.talend.designer.core.model.utils.emf.talendfile.ProcessType;
import org.talend.designer.core.model.utils.emf.talendfile.SubjobType;
import org.talend.designer.core.model.utils.emf.talendfile.TalendFileFactory;
import org.talend.designer.joblet.model.JobletProcess;
import org.talend.designer.joblet.ui.models.AbstractJobletComponent;
import org.talend.designer.mapper.model.emf.mapper.AbstractInOutTable;
import org.talend.designer.mapper.model.emf.mapper.MapperData;
import org.talend.designer.mapper.model.emf.mapper.MapperPackage;
import org.talend.designer.mapper.model.emf.mapper.MapperTableEntry;
import org.talend.designer.sparkjoblet.model.sparkJobletProperties.SparkJobletProcessItem;

/** Plans one bounded Spark row-path change against a detached copy. Does not write either design. */
final class SparkBatchGraph {
    private static final String FLOW = "FLOW";
    private static final String OUTPUT = "OUTPUT_1";
    private static final String FAMILY = "Spark Joblets";
    private static final String COMPONENT = "tJava";
    private static final String NORMALIZE = "normalizeSparkJavaFlags";
    private static final String SET_CODE = "setSparkJavaCode";
    private static final int FLOW_MAIN_LINE_STYLE = 0; // EConnectionType.FLOW_MAIN's persisted ID.
    private static final List<String> INTERMEDIATE_FLAGS = List.of("START", "SUBTREE_START", "END_OF_FLOW");
    private static final List<String> LAYOUT = List.of("posX", "posY", "offsetLabelX", "offsetLabelY", "sizeX", "sizeY");
    private static final Pattern COMMENT_LINE = Pattern.compile("[ \\t\\f]*(?://.*)?");

    record Plan(ProcessType expected, String diff) {}

    static final class Refusal extends IllegalArgumentException {
        private Refusal(String reason) { super(reason); }
        String reason() { return getMessage(); }
    }

    interface JavaNode {
        NodeType create(String id, int x, int y) throws Exception;
    }

    interface JobletDefinition {
        JobletProcess find(NodeType instance);
    }

    static Plan plan(ProcessType original, EditJobGraph.Request request) throws Exception {
        return plan(original, request, SparkBatchGraph::nativeJava, SparkBatchGraph::nativeJoblet);
    }

    static Plan plan(ProcessType original, EditJobGraph.Request request, JavaNode javaNode,
            JobletDefinition joblet) throws Exception {
        require(!(original instanceof JobletProcess) && "Spark".equals(original.getFramework())
            && "Big_Data_Batch".equals(original.getJobType()), "expected a Spark Batch Job");
        require(request.ops().size() == 1, "expected exactly one Spark Batch operation");
        var op = Json.map(request.ops().getFirst());
        String kind = string(op.get("op"), "op");
        ProcessType expected = copy(original);
        if (SET_CODE.equals(kind)) return setCode(expected, op);
        Map<String, NodeType> nodes = new LinkedHashMap<>();
        Set<String> names = new HashSet<>();
        for (Object raw : expected.getNode()) {
            var node = (NodeType) raw;
            String id = ref(value(node, "UNIQUE_NAME"), "native node ID");
            require(names.add(fold(id)), "ambiguous native node ID: " + id);
            nodes.put(id, node);
        }
        List<ConnectionType> edges = new ArrayList<>();
        for (Object raw : expected.getConnection()) {
            var edge = (ConnectionType) raw;
            edges.add(edge);
            reserve(names, edge.getSource(), edge.getTarget(), edge.getLabel(), tech(edge), edge.getMetaname());
        }
        if (NORMALIZE.equals(kind)) return normalizeFlags(expected, op, nodes, edges);
        for (NodeType node : nodes.values()) {
            for (Object meta : node.getMetadata()) reserve(names, ((MetadataType) meta).getName());
        }
        for (Object raw : expected.getSubjob())
            reserve(names, technicalName(((SubjobType) raw).getElementParameter()));
        int suffix = 1;
        while (names.contains(fold(COMPONENT + "_" + suffix))) suffix++;
        String id = COMPONENT + "_" + suffix;
        names.add(fold(id));

        NodeType replaced = null;
        ConnectionType incoming;
        ConnectionType outgoing = null;
        MetadataType schema;
        int x;
        int y;
        String from;
        String to;
        String outputLabel;
        switch (kind) {
            case "insertSparkJava" -> {
                fields(op, kind, "op", "from", "to", "label", "newFlow", "column", "row");
                from = ref(op.get("from"), "source node ID");
                to = ref(op.get("to"), "target node ID");
                String label = ref(op.get("label"), "original row label");
                var matching = edges.stream().filter(edge -> fold(label).equals(fold(edge.getLabel()))).toList();
                require(matching.size() == 1, "row label not found or ambiguous: " + label);
                incoming = matching.getFirst();
                require(label.equals(incoming.getLabel()) && from.equals(incoming.getSource())
                    && to.equals(incoming.getTarget()), "original row label and endpoints must match exactly");
                require(edges.stream().filter(edge -> to.equalsIgnoreCase(edge.getTarget()) && row(edge)).count() == 1,
                    "ambiguous downstream row inputs: " + to);
                outputLabel = identifier(op.get("newFlow"), "newFlow");
                require(!names.contains(fold(outputLabel)), "graph name collision: " + outputLabel);
                int grid = request.grid();
                require(grid >= 1 && grid <= 400, "invalid grid");
                x = integer(op.get("column"), 0, 10000 / grid, "column") * grid;
                y = integer(op.get("row"), 0, 10000 / grid, "row") * grid;
                require(nodes.values().stream().noneMatch(n -> x == n.getPosX() && y == n.getPosY()),
                    "grid cell already occupied");
                schema = sourceSchema(nodes, incoming);
                NodeType downstream = downstream(nodes, from, to);
                require(!hasOpaqueModel(downstream), "affected downstream node has an opaque component model: " + to);
                checkReferences(downstream, label, null, null, null);
            }
            case "replaceSparkJoblet" -> {
                fields(op, kind, "op", "node");
                String old = ref(op.get("node"), "Joblet node ID");
                replaced = nodes.get(old);
                require(replaced != null && FAMILY.equals(value(replaced, "FAMILY")), "expected a Spark Joblet instance: " + old);
                requireActive(replaced.getElementParameter());
                var in = edges.stream().filter(edge -> old.equalsIgnoreCase(edge.getTarget())).toList();
                var out = edges.stream().filter(edge -> old.equalsIgnoreCase(edge.getSource())).toList();
                require(in.size() == 1 && out.size() == 1, "Spark Joblet must have one incoming and one outgoing connection");
                incoming = in.getFirst();
                outgoing = out.getFirst();
                require(old.equals(incoming.getTarget()) && old.equals(outgoing.getSource())
                    && incoming != outgoing, "ambiguous Spark Joblet endpoints");
                from = ref(incoming.getSource(), "source node ID");
                to = ref(outgoing.getTarget(), "target node ID");
                require(!old.equals(from) && !old.equals(to), "cyclic Spark Joblet boundary");
                NodeType target = downstream(nodes, from, to);
                require(OUTPUT.equals(outgoing.getConnectorName()), "expected the physical OUTPUT_1 connector");
                JobletProcess definition = joblet.find(replaced);
                require(definition != null, "native Spark Joblet definition is unavailable");
                require(oneInputOutput(definition), "Spark Joblet must have one input and one OUTPUT_1 port (no extra ports)");
                require(replaced.getMetadata().size() == 2, "unsupported Spark Joblet schema ports");
                var inputSchema = table(replaced, FLOW, old);
                require(EcoreUtil.equals(inputSchema.getColumn(), sourceSchema(nodes, incoming).getColumn()),
                    "Spark Joblet input schema disagrees with its upstream schema");
                schema = sourceSchema(nodes, outgoing);
                outputLabel = ref(outgoing.getLabel(), "output row label");
                checkReplacementDownstream(target, edges, outgoing, schema);
                x = replaced.getPosX();
                y = replaced.getPosY();
                checkReferences(expected, old, replaced, incoming, outgoing);
            }
            default -> throw new IllegalArgumentException("unknown Spark Batch operation: " + kind);
        }
        requireActive(nodes.get(from).getElementParameter());
        requireActive(nodes.get(to).getElementParameter());
        requireMainEdge(incoming, true);
        if (outgoing != null) requireMainEdge(outgoing, true);
        checkIdentity(edges, incoming);
        if (outgoing != null) checkIdentity(edges, outgoing);
        NodeType java = copy(javaNode.create(id, x, y));
        require(COMPONENT.equals(java.getComponentName()) && id.equals(value(java, "UNIQUE_NAME"))
            && java.getPosX() == x && java.getPosY() == y
            && value(java, "CODE") != null && value(java, "CLASS_CODE") != null
            && java.getMetadata().size() == 1, "native Spark tJava snapshot does not match the plan");
        for (String code : List.of("CODE", "CLASS_CODE", "IMPORT"))
            require(commentsOnly(value(java, code)), "native Spark tJava has executable default " + code);
        var nativeTable = (MetadataType) java.getMetadata().getFirst();
        require(FLOW.equals(nativeTable.getConnector()), "native Spark tJava FLOW metadata is unavailable");
        requireActive(java.getElementParameter());
        setIntermediateFlags(java, false);
        var output = copy(schema);
        output.setConnector(FLOW);
        output.setName(id);
        output.setLabel(id);
        java.getMetadata().set(0, output);
        incoming.setTarget(id);
        if (replaced == null) {
            expected.getNode().add(java);
            expected.getConnection().add(flow(id, to, outputLabel));
        } else {
            for (String name : LAYOUT) {
                var feature = replaced.eClass().getEStructuralFeature(name);
                if (replaced.eIsSet(feature)) java.eSet(feature, replaced.eGet(feature, false));
                else java.eUnset(feature);
            }
            expected.getNode().set(expected.getNode().indexOf(replaced), java);
            outgoing.setSource(id);
            outgoing.setConnectorName(FLOW);
            outgoing.setMetaname(id);
            outgoing.unsetOutputId();
        }
        return new Plan(expected, diff(kind, id, x, y, from, to, incoming.getLabel(), outputLabel));
    }

    private static Plan setCode(ProcessType expected, Map<String, Object> op) throws Exception {
        if (!op.keySet().equals(Set.of("op", "expectedVersion", "updates"))
                || !(op.get("expectedVersion") instanceof String version) || !version.matches("[0-9]+\\.[0-9]+")
                || !(op.get("updates") instanceof List<?> updates) || updates.isEmpty() || updates.size() > 64)
            throw new Refusal("spark-java-code-invalid-request");
        Map<String, NodeType> nodes = new LinkedHashMap<>();
        Set<String> names = new HashSet<>();
        for (Object raw : expected.getNode()) {
            var node = (NodeType) raw;
            String id = exactParameter(node, "UNIQUE_NAME", "spark-java-code-target-invalid").getValue();
            if (!safeCodeId(id) || !names.add(fold(id))) throw new Refusal("spark-java-code-target-invalid");
            nodes.put(id, node);
        }
        var digest = MessageDigest.getInstance("SHA-256");
        var hex = HexFormat.of();
        List<String> diffs = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Object raw : updates) {
            if (!(raw instanceof Map<?, ?> update) || !update.keySet().equals(Set.of("node", "code")))
                throw new Refusal("spark-java-code-invalid-request");
            if (!(update.get("node") instanceof String id) || !safeCodeId(id) || !seen.add(fold(id)))
                throw new Refusal("spark-java-code-target-invalid");
            NodeType node = nodes.get(id);
            if (node == null || !COMPONENT.equals(node.getComponentName()))
                throw new Refusal("spark-java-code-target-invalid");
            var code = exactParameter(node, "CODE", "spark-java-code-parameter-invalid");
            String before = code.getValue();
            if (!"MEMO_EDITOR_JAVA".equals(code.getField()) || before == null || !xmlText(before))
                throw new Refusal("spark-java-code-parameter-invalid");
            if (!(update.get("code") instanceof String after) || !xmlText(after)
                    || after.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c) || c == 0xfeff))
                throw new Refusal("spark-java-code-value-invalid");
            if (before.equals(after)) throw new Refusal("spark-java-code-unchanged");
            diffs.add("{\"node\":" + quote(id) + ",\"beforeSha256\":"
                + quote(hex.formatHex(digest.digest(before.getBytes(StandardCharsets.UTF_8)))) + ",\"afterSha256\":"
                + quote(hex.formatHex(digest.digest(after.getBytes(StandardCharsets.UTF_8)))) + "}");
            // Only the detached copy is mutable here. Any later refusal leaves the whole pinned design untouched.
            code.setValue(after);
        }
        return new Plan(expected, "{\"op\":\"" + SET_CODE + "\",\"updates\":[" + String.join(",", diffs) + "]}");
    }

    private static ElementParameterType exactParameter(NodeType node, String name, String reason) {
        ElementParameterType found = null;
        for (Object raw : node.getElementParameter()) {
            var parameter = (ElementParameterType) raw;
            if (!name.equalsIgnoreCase(parameter.getName())) continue;
            if (found != null || !name.equals(parameter.getName())) throw new Refusal(reason);
            found = parameter;
        }
        if (found == null) throw new Refusal(reason);
        return found;
    }

    private static boolean safeCodeId(String id) { return id != null && id.matches("[A-Za-z0-9_-]{1,128}"); }

    private static boolean xmlText(String value) {
        // XML 1.0 Char; codePoints() joins valid surrogate pairs and leaves unpaired surrogates out of these ranges.
        return value.codePoints().allMatch(c -> c == '\t' || c == '\n' || c == '\r'
            || c >= 0x20 && c <= 0xd7ff || c >= 0xe000 && c <= 0xfffd || c >= 0x10000 && c <= 0x10ffff);
    }

    private static Plan normalizeFlags(ProcessType expected, Map<String, Object> op, Map<String, NodeType> nodes,
            List<ConnectionType> edges) {
        fields(op, NORMALIZE, "op", "node");
        String id = ref(op.get("node"), "tJava node ID");
        NodeType java = nodes.get(id);
        if (java == null || !COMPONENT.equals(java.getComponentName()) || hasOpaqueModel(java))
            throw new Refusal("spark-java-main-path-required");
        for (Object raw : expected.getSubjob()) {
            if (id.equalsIgnoreCase(technicalName(((SubjobType) raw).getElementParameter())))
                throw new Refusal("spark-java-main-path-required");
        }
        var inputs = edges.stream().filter(edge -> id.equalsIgnoreCase(edge.getTarget())).toList();
        var outputs = edges.stream().filter(edge -> id.equalsIgnoreCase(edge.getSource())).toList();
        if (inputs.size() != 1 || outputs.size() != 1) throw new Refusal("spark-java-main-path-required");
        var in = inputs.getFirst();
        var out = outputs.getFirst();
        String from = in.getSource();
        String to = out.getTarget();
        if (!id.equals(in.getTarget()) || !id.equals(out.getSource()) || id.equals(from) || id.equals(to)
                || !nodes.containsKey(from) || !nodes.containsKey(to) || from.equals(to))
            throw new Refusal("spark-java-main-path-required");
        requireActive(nodes.get(from).getElementParameter());
        requireActive(java.getElementParameter());
        requireActive(nodes.get(to).getElementParameter());
        requireMainEdge(in, true);
        requireMainEdge(out, false);
        // Verify that each edge has a native row binding. A replaced Joblet can transform its input schema.
        sourceSchema(nodes, in);
        sourceSchema(nodes, out);
        checkIdentity(edges, in);
        checkIdentity(edges, out);
        setIntermediateFlags(java, true);
        return new Plan(expected, diff(NORMALIZE, id, java.getPosX(), java.getPosY(), from, to, in.getLabel(), out.getLabel()));
    }

    private static String diff(String kind, String id, int x, int y, String from, String to, String inputLabel, String outputLabel) {
        return "{\"op\":" + quote(kind) + ",\"node\":" + quote(id)
            + ",\"x\":" + x + ",\"y\":" + y + ",\"from\":" + quote(from) + ",\"to\":" + quote(to)
            + ",\"inputLabel\":" + quote(inputLabel) + ",\"outputLabel\":" + quote(outputLabel) + "}";
    }

    private static void requireMainEdge(ConnectionType edge, boolean physicalOutputAllowed) {
        if (!edge.isSetLineStyle() || edge.getLineStyle() != FLOW_MAIN_LINE_STYLE
                || (!FLOW.equals(edge.getConnectorName()) && !(physicalOutputAllowed && OUTPUT.equals(edge.getConnectorName()))))
            throw new Refusal("spark-java-main-path-required");
        requireActive(edge.getElementParameter());
    }

    private static void requireActive(List<?> parameters) {
        boolean seen = false;
        for (Object raw : parameters) {
            var param = (ElementParameterType) raw;
            if (!"ACTIVATE".equalsIgnoreCase(param.getName())) continue;
            if (seen || !"ACTIVATE".equals(param.getName()) || !"true".equals(param.getValue()))
                throw new Refusal("spark-java-inactive-path");
            seen = true;
        }
    }

    private static void setIntermediateFlags(NodeType java, boolean refuseNoop) {
        var flags = new ArrayList<ElementParameterType>();
        for (String name : INTERMEDIATE_FLAGS) {
            ElementParameterType flag = null;
            for (Object raw : java.getElementParameter()) {
                var p = (ElementParameterType) raw;
                if (!name.equalsIgnoreCase(p.getName())) continue;
                if (flag != null || !name.equals(p.getName()) || !"CHECK".equals(p.getField())
                        || (!"true".equals(p.getValue()) && !"false".equals(p.getValue())))
                    throw new Refusal("spark-java-invalid-flags");
                flag = p;
            }
            if (flag == null) throw new Refusal("spark-java-invalid-flags");
            flags.add(flag);
        }
        if (refuseNoop && flags.stream().noneMatch(p -> "true".equals(p.getValue())))
            throw new Refusal("spark-java-flags-already-normalized");
        for (var flag : flags) if ("true".equals(flag.getValue())) flag.setValue("false");
    }

    private static NodeType nativeJava(String id, int x, int y) throws Exception {
        var spec = new CreateJobGraph.Spec(id, COMPONENT, x, y, List.of(), null);
        // The scratch designer supplies version, CODE/CLASS_CODE and all other native provider defaults.
        return (NodeType) CreateJobGraph.sparkBranch(List.of(spec), List.of()).getNode().getFirst();
    }

    private static boolean commentsOnly(String text) {
        // Java expands Unicode escapes before recognizing // comments.
        return text == null || !text.contains("\\u") && text.indexOf(0) < 0 && text.indexOf('\u0085') < 0
            && text.indexOf('\u2028') < 0 && text.indexOf('\u2029') < 0
            && text.lines().allMatch(line -> COMMENT_LINE.matcher(line).matches());
    }

    private static JobletProcess nativeJoblet(NodeType instance) {
        var palette = ComponentsFactoryProvider.getInstance();
        require(palette != null && !palette.isInitializing(), "Studio component registry is unavailable or still initializing");
        String name = instance.getComponentName();
        if (name == null || name.isBlank()) return null;
        var component = palette.get(name, "SPARK");
        // The native Process loader also consults the dedicated Joblet lookup when generic palette resolution misses.
        if (component == null) component = palette.getJobletComponent(name, "SPARK");
        if (!(component instanceof AbstractJobletComponent joblet) || !"SPARK".equals(joblet.getType())
                || !FAMILY.equals(joblet.getOriginalFamilyName())) return null;
        var property = joblet.getProperty();
        if (property == null || !(property.getItem() instanceof SparkJobletProcessItem item)) return null;
        String version = value(instance, "PROCESS_TYPE_VERSION");
        require(version == null || "Latest".equals(version) || version.equals(property.getVersion()),
            "pinned Spark Joblet definition does not match the native component registry");
        return item.getJobletProcess();
    }

    private static boolean oneInputOutput(JobletProcess definition) {
        var ports = definition.getJobletNodes();
        return ports.size() == 2
            && ports.stream().filter(port -> !port.isTrigger() && port.isInput()
                && "INPUT".equals(port.getComponentName())).count() == 1
            && ports.stream().filter(port -> !port.isTrigger() && !port.isInput()
                && "OUTPUT".equals(port.getComponentName()) && OUTPUT.equals(value(port, "UNIQUE_NAME"))).count() == 1;
    }

    private static NodeType downstream(Map<String, NodeType> nodes, String from, String to) {
        require(!from.equals(to) && nodes.containsKey(from) && nodes.containsKey(to), "missing or cyclic row endpoints");
        return nodes.get(to);
    }

    private static boolean hasOpaqueModel(NodeType target) {
        return target.getNodeData() != null || (target.getStringData() != null && !target.getStringData().isBlank())
            || hasBinaryData(target);
    }

    private static boolean hasBinaryData(NodeType target) {
        return target.getBinaryData() != null && target.getBinaryData().length != 0;
    }

    /** Also used on the live target before the save transaction takes its baseline copy. */
    static void checkMapperProxies(NodeType target) {
        if (!"tMap".equals(target.getComponentName())) return;
        checkProxy(target);
        for (var contents = EcoreUtil.<EObject>getAllContents(target, false); contents.hasNext();)
            checkProxy(contents.next());
    }

    private static void checkProxy(EObject object) {
        if (object.eIsProxy()) throw new Refusal("downstream-tmap-unresolved-proxy");
        for (var ref : object.eClass().getEAllReferences()) {
            if (ref.isContainment() || ref.isContainer() || !object.eIsSet(ref)) continue;
            Object value = object.eGet(ref, false);
            if (value instanceof EObject linked && linked.eIsProxy())
                throw new Refusal("downstream-tmap-unresolved-proxy");
            if (value instanceof List<?> list) {
                if (list instanceof InternalEList<?> unresolved) list = unresolved.basicList();
                for (Object entry : list)
                    if (entry instanceof EObject linked && linked.eIsProxy())
                        throw new Refusal("downstream-tmap-unresolved-proxy");
            }
        }
    }

    private static void checkReplacementDownstream(NodeType target, List<ConnectionType> edges,
            ConnectionType outgoing, MetadataType schema) {
        if (!"tMap".equals(target.getComponentName())) {
            if (hasOpaqueModel(target)) throw new Refusal("downstream-opaque-model");
            return;
        }
        checkMapperProxies(target);
        if (target.getStringData() != null || hasBinaryData(target)) throw new Refusal("downstream-opaque-model");
        if (!(target.getNodeData() instanceof MapperData data) || data.eClass() != MapperPackage.Literals.MAPPER_DATA)
            throw new Refusal("downstream-tmap-unknown-model");
        if (edges.stream().filter(edge -> outgoing.getTarget().equalsIgnoreCase(edge.getTarget())).count() != 1)
            throw new Refusal("downstream-tmap-input-edge-ambiguous");
        var known = Set.of(MapperPackage.Literals.INPUT_TABLE, MapperPackage.Literals.OUTPUT_TABLE,
            MapperPackage.Literals.VAR_TABLE, MapperPackage.Literals.MAPPER_TABLE_ENTRY, MapperPackage.Literals.UI_PROPERTIES);
        for (var contents = EcoreUtil.<EObject>getAllContents(data, false); contents.hasNext();) {
            EObject object = contents.next();
            if (!known.contains(object.eClass())) throw new Refusal("downstream-tmap-unknown-model");
            String expression = object instanceof MapperTableEntry entry ? entry.getExpression()
                : object instanceof AbstractInOutTable table ? table.getExpressionFilter() : null;
            // A Java escape can spell the removed identifier without leaving its literal text in XMI.
            if (expression != null && expression.contains("\\u")) throw new Refusal("removed-node-reference");
        }
        var inputs = data.getInputTables();
        if (inputs.size() != 1 || !outgoing.getLabel().equals(inputs.getFirst().getName()))
            throw new Refusal("downstream-tmap-input-binding-mismatch");
        var columns = new LinkedHashMap<String, ColumnType>();
        for (Object raw : schema.getColumn()) {
            var column = (ColumnType) raw;
            columns.put(column.getName(), column);
        }
        var seen = new HashSet<String>();
        for (var entry : inputs.getFirst().getMapperTableEntries()) {
            var column = columns.get(entry.getName());
            if (column == null || !seen.add(entry.getName())
                    || (entry.eIsSet(MapperPackage.Literals.MAPPER_TABLE_ENTRY__TYPE)
                        && !column.getType().equals(entry.getType()))
                    || (entry.eIsSet(MapperPackage.Literals.MAPPER_TABLE_ENTRY__NULLABLE)
                        && column.isNullable() != entry.isNullable()))
                throw new Refusal("downstream-tmap-input-schema-mismatch");
        }
    }

    private static boolean row(ConnectionType edge) {
        String connector = edge.getConnectorName();
        return connector != null && (connector.startsWith("FLOW") || connector.startsWith("OUTPUT") || "LOOKUP".equals(connector));
    }

    private static MetadataType sourceSchema(Map<String, NodeType> nodes, ConnectionType edge) {
        String connector = edge.getConnectorName();
        require(FLOW.equals(connector) || OUTPUT.equals(connector), "unsupported row connector: " + connector);
        String name = ref(edge.getMetaname(), "source schema name");
        require(!OUTPUT.equals(connector) || OUTPUT.equals(name), "physical OUTPUT_1 schema name must match its connector");
        NodeType source = nodes.get(edge.getSource());
        require(source != null, "source schema owner not found: " + edge.getSource());
        return table(source, connector, name);
    }

    private static MetadataType table(NodeType node, String connector, String name) {
        MetadataType found = null;
        for (Object raw : node.getMetadata()) {
            var table = (MetadataType) raw;
            if (!connector.equals(table.getConnector()) || !fold(name).equals(fold(table.getName()))) continue;
            require(found == null && name.equals(table.getName()), "ambiguous source schema: " + name);
            found = table;
        }
        require(found != null && !found.getColumn().isEmpty(), "missing or empty source schema: " + name);
        var columnNames = new HashSet<String>();
        for (Object raw : found.getColumn()) {
            var column = (ColumnType) raw;
            require(column.getName() != null && !column.getName().isBlank() && column.getType() != null
                    && !column.getType().isBlank() && columnNames.add(fold(column.getName())),
                "ambiguous or incomplete source schema column: " + name);
        }
        return found;
    }

    private static void checkIdentity(List<ConnectionType> edges, ConnectionType selected) {
        String label = ref(selected.getLabel(), "existing row label");
        String id = tech(selected);
        if (id != null) ref(id, "existing row identity");
        for (ConnectionType edge : edges) {
            if (edge == selected) continue;
            String otherLabel = fold(edge.getLabel());
            String otherId = fold(tech(edge));
            require(!fold(label).equals(otherLabel) && !fold(label).equals(otherId)
                && (id == null || !fold(id).equals(otherId) && !fold(id).equals(otherLabel)),
                "ambiguous row label or identity: " + label);
        }
    }

    private static ConnectionType flow(String from, String to, String label) {
        var edge = TalendFileFactory.eINSTANCE.createConnectionType();
        edge.setConnectorName(FLOW);
        edge.setLineStyle(FLOW_MAIN_LINE_STYLE);
        edge.setSource(from);
        edge.setTarget(to);
        edge.setMetaname(from);
        edge.setLabel(label);
        edge.getElementParameter().add(param("UNIQUE_NAME", "TEXT", label));
        return edge;
    }

    private static void checkReferences(EObject root, String id, NodeType removed, ConnectionType in, ConnectionType out) {
        // Match generated identifiers as well as plain names (e.g. rdd_row1 and Joblet_1_NB_LINE).
        var token = Pattern.compile("(?i)(?<![A-Za-z0-9])" + Pattern.quote(id) + "(?![A-Za-z0-9])");
        checkFeatures(root, token, removed, in, out);
        for (var contents = EcoreUtil.<EObject>getAllContents(root, false); contents.hasNext();) {
            EObject object = contents.next();
            if (object == removed) contents.prune();
            else checkFeatures(object, token, removed, in, out);
        }
    }

    private static void checkFeatures(EObject object, Pattern token, NodeType removed, ConnectionType in, ConnectionType out) {
        for (var feature : object.eClass().getEAllStructuralFeatures()) {
            if (feature.isTransient() || feature.isDerived() || !object.eIsSet(feature)) continue;
            if (feature instanceof EReference reference && reference.isContainment()) continue;
            if ((object == in && "target".equals(feature.getName())) || (object == out && "source".equals(feature.getName()))) continue;
            Object value = object.eGet(feature, false);
            if (references(token, removed, value)) {
                if (removed != null) throw new Refusal("removed-node-reference");
                throw new IllegalArgumentException("unresolved reference to the original row");
            }
        }
    }

    private static boolean references(Pattern token, NodeType removed, Object value) {
        if (value instanceof String text) return token.matcher(text).find();
        if (value instanceof InternalEObject object) {
            if (object.eIsProxy()) return token.matcher(object.eProxyURI().toString()).find();
            for (EObject current = object; current != null; current = current.eContainer())
                if (current == removed) return true;
        }
        if (value instanceof Iterable<?> values) {
            if (value instanceof InternalEList<?> unresolved) values = unresolved.basicList();
            for (Object item : values) if (references(token, removed, item)) return true;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static <T extends EObject> T copy(T original) {
        Objects.requireNonNull(original, "native Spark model is missing");
        var copier = new EcoreUtil.Copier(false) {
            @Override
            protected void copyAttributeValue(EAttribute attr, EObject object, Object value, EStructuralFeature.Setting setting) {
                super.copyAttributeValue(attr, object, value instanceof byte[] bytes ? bytes.clone() : value, setting);
            }
        };
        T copy = (T) copier.copy(original);
        copier.copyReferences();
        return copy;
    }

    private static String value(NodeType node, String name) {
        var p = parameter(node.getElementParameter(), name);
        return p == null ? null : p.getValue();
    }

    private static String tech(ConnectionType edge) { return technicalName(edge.getElementParameter()); }

    private static String technicalName(List<?> params) {
        var p = parameter(params, "UNIQUE_NAME");
        return p == null ? null : p.getValue();
    }

    private static String fold(String name) { return name == null ? "" : name.toLowerCase(Locale.ROOT); }

    private static void reserve(Set<String> names, String... values) {
        for (String value : values) if (value != null && !value.isBlank()) names.add(fold(value));
    }
}
