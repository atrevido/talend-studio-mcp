package dev.talend.mcp;

import static dev.talend.mcp.CreateJobGraph.*;
import static dev.talend.mcp.EditJobGraph.diff;
import static dev.talend.mcp.EditJobGraph.parameter;
import static dev.talend.mcp.EditJobGraph.ref;
import static dev.talend.mcp.McpActivator.quote;
import static org.talend.designer.core.model.utils.emf.talendfile.TalendFilePackage.Literals.PROCESS_TYPE__CONNECTION;
import static org.talend.designer.core.model.utils.emf.talendfile.TalendFilePackage.Literals.PROCESS_TYPE__NODE;
import static org.talend.designer.core.model.utils.emf.talendfile.TalendFilePackage.Literals.PROCESS_TYPE__SUBJOB;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.talend.designer.core.model.utils.emf.talendfile.ColumnType;
import org.talend.designer.core.model.utils.emf.talendfile.ConnectionType;
import org.talend.designer.core.model.utils.emf.talendfile.ElementParameterType;
import org.talend.designer.core.model.utils.emf.talendfile.MetadataType;
import org.talend.designer.core.model.utils.emf.talendfile.NodeType;
import org.talend.designer.core.model.utils.emf.talendfile.ProcessType;
import org.talend.designer.core.model.utils.emf.talendfile.SubjobType;
import org.talend.designer.joblet.model.JobletProcess;

/** Appends one small native FLOW path; never replaces a Joblet, port, or existing schema. */
final class SparkJobletGraph {
    private static final String SOURCE = "tFixedFlowInput";
    private static final String SQL = "tSqlRow";
    private static final String SINK = "tLogRow";

    private record Cell(int x, int y) {}
    private record Added(String component, Cell cell, Object params) {}

    record Branch(List<Spec> nodes, List<Link> links, boolean anchored, List<String> diffs) {
        EditJobGraph.Changes stage(JobletProcess target, ProcessType nativeDesign) {
            require(nativeDesign != target && nativeDesign.getNode().size() == nodes.size()
                    && nativeDesign.getConnection().size() == links.size(),
                "native Spark branch size differs from the plan");
            Map<String, NodeType> nativeNodes = new LinkedHashMap<>();
            for (Object raw : nativeDesign.getNode()) {
                var node = (NodeType) raw;
                require(nativeNodes.putIfAbsent(nodeId(node), node) == null, "duplicate native Spark node");
            }
            List<NodeType> additions = new ArrayList<>();
            for (Spec spec : nodes) {
                NodeType node = nativeNodes.get(spec.id());
                require(node != null && spec.component().equals(node.getComponentName())
                    && spec.x() == node.getPosX() && spec.y() == node.getPosY()
                    && spec.columns().equals(flowSchema(node, spec.id())),
                    "native Spark node or schema differs from the plan: " + spec.id());
                if (!anchored || spec != nodes.getFirst()) additions.add(node);
            }
            for (Link link : links) {
                int matches = 0;
                for (Object raw : nativeDesign.getConnection()) {
                    var edge = (ConnectionType) raw;
                    if ("FLOW".equals(edge.getConnectorName()) && link.from().equals(edge.getSource())
                            && link.to().equals(edge.getTarget()) && link.label().equals(edge.getLabel())
                            && link.from().equals(edge.getMetaname())
                            && link.label().equals(technicalName(edge.getElementParameter()))) matches++;
                }
                require(matches == 1, "native FLOW endpoints, schema or name differ from the plan: " + link.label());
            }
            require(nativeDesign.getSubjob().size() <= 1, "native branch created more than one subjob");
            for (Object raw : nativeDesign.getSubjob()) {
                require(nodes.getFirst().id().equals(technicalName(((SubjobType) raw).getElementParameter())),
                    "native subjob root differs from the plan");
            }
            var changes = new EditJobGraph.Changes();
            changes.diffs.addAll(diffs);
            changes.append(target, PROCESS_TYPE__NODE, additions);
            changes.append(target, PROCESS_TYPE__CONNECTION, nativeDesign.getConnection());
            if (!anchored) changes.append(target, PROCESS_TYPE__SUBJOB, nativeDesign.getSubjob());
            return changes;
        }
    }

    static Branch plan(JobletProcess target, EditJobGraph.Request request) {
        require(request.structural(), "expected structural graph operations");
        Map<String, NodeType> existing = new LinkedHashMap<>();
        Set<String> names = new HashSet<>();
        Set<Cell> occupied = new HashSet<>();
        for (Object raw : target.getNode()) register((NodeType) raw, existing, names, occupied);
        for (var port : target.getJobletNodes()) register(port, null, names, occupied);
        Set<String> usedOutputs = new HashSet<>();
        for (Object raw : target.getConnection()) {
            var edge = (ConnectionType) raw;
            reserve(names, edge.getLabel());
            reserve(names, technicalName(edge.getElementParameter()));
            // Also reserve names in dangling edges; additions must never silently repair/rebind an old graph.
            reserve(names, edge.getSource());
            reserve(names, edge.getTarget());
            if (edge.getSource() != null) usedOutputs.add(fold(edge.getSource()));
        }
        for (Object raw : target.getSubjob()) reserve(names, technicalName(((SubjobType) raw).getElementParameter()));

        Map<String, Added> added = new LinkedHashMap<>();
        Map<String, List<Column>> schemas = new LinkedHashMap<>();
        Map<String, Link> outgoing = new LinkedHashMap<>();
        Set<String> incoming = new HashSet<>();
        List<String> diffs = new ArrayList<>();
        for (Object raw : request.ops()) {
            var op = Json.map(raw);
            String kind = string(op.get("op"), "op");
            switch (kind) {
                case "addNode" -> {
                    fields(op, kind, "op", "node", "component", "column", "row", "parameters");
                    String id = uniqueIdentifier(op.get("node"), names, "node ID");
                    String component = string(op.get("component"), "component");
                    require(Set.of(SOURCE, SQL, SINK).contains(component), "unsupported Spark component: " + component);
                    int grid = request.grid();
                    var cell = new Cell(integer(op.get("column"), 0, 10000 / grid, "column") * grid,
                        integer(op.get("row"), 0, 10000 / grid, "row") * grid);
                    require(occupied.add(cell), "grid cell already occupied: " + id);
                    added.put(id, new Added(component, cell, Json.map(op.get("parameters"))));
                    diffs.add(diff(kind, ",\"node\":" + quote(id), "null", "{\"component\":" + quote(component)
                        + ",\"posX\":" + cell.x + ",\"posY\":" + cell.y + "}"));
                }
                case "setSchema" -> {
                    fields(op, kind, "op", "node", "schema");
                    String id = ref(op.get("node"), "node ID");
                    var columns = schema(op.get("schema"));
                    require(schemas.putIfAbsent(id, columns) == null, "duplicate setSchema: " + id);
                    var json = columns.stream().map(col -> "{\"name\":" + quote(col.name()) + ",\"type\":" + quote(col.type())
                        + ",\"nullable\":" + col.nullable() + "}").toList();
                    diffs.add(diff(kind, ",\"node\":" + quote(id), "null", "[" + String.join(",", json) + "]"));
                }
                case "connect" -> {
                    fields(op, kind, "op", "from", "to", "label", "connector");
                    require("FLOW".equals(op.get("connector")), "only FLOW connections are supported");
                    String from = ref(op.get("from"), "source node ID");
                    String to = ref(op.get("to"), "target node ID");
                    String label = uniqueIdentifier(op.get("label"), names, "FLOW label");
                    require(!from.equals(to), "FLOW cycle: " + from);
                    require(outgoing.putIfAbsent(from, new Link(from, to, label)) == null && incoming.add(to),
                        "each FLOW port accepts at most one connection in a structural batch");
                    diffs.add(diff(kind, ",\"from\":" + quote(from) + ",\"to\":" + quote(to), "null",
                        "{\"label\":" + quote(label) + ",\"connector\":\"FLOW\"}"));
                }
                default -> throw new IllegalArgumentException("unknown structural graph operation: " + kind);
            }
        }
        require(!added.isEmpty() && added.keySet().equals(schemas.keySet()), "exactly one setSchema per new node is required");
        require(added.keySet().containsAll(incoming), "FLOW targets must be new nodes; physical ports are not supported");
        var anchors = outgoing.keySet().stream().filter(id -> !added.containsKey(id)).toList();
        require(anchors.size() <= 1, "one existing source at most can anchor a branch");
        NodeType anchor = anchors.isEmpty() ? null : existing.get(anchors.getFirst());
        require(anchors.isEmpty() || anchor != null && SOURCE.equals(anchor.getComponentName()),
            "existing FLOW source must be a tFixedFlowInput; physical ports are not supported");
        Map<String, Spec> candidates = new LinkedHashMap<>();
        for (var entry : added.entrySet()) {
            String id = entry.getKey();
            var add = entry.getValue();
            var columns = schemas.get(id);
            candidates.put(id, new Spec(id, add.component, add.cell.x, add.cell.y, columns,
                parameters(add.component, add.params, columns)));
        }
        if (anchor != null) {
            String id = anchors.getFirst();
            require(!usedOutputs.contains(fold(id)), "existing source FLOW output is not free: " + id);
            var active = parameter(anchor.getElementParameter(), "ACTIVATE");
            require(active != null && "true".equals(active.getValue()), "existing source is not provably active: " + id);
            for (String name : List.of("SCHEMA_TYPE", "SCHEMA:SCHEMA_TYPE")) {
                var kind = parameter(anchor.getElementParameter(), name);
                require(kind == null || "BUILT_IN".equals(kind.getValue()), "existing source schema is not built-in: " + id);
            }
            candidates.put(id, new Spec(id, SOURCE, anchor.getPosX(), anchor.getPosY(), flowSchema(anchor, id), null));
        }

        var roots = candidates.keySet().stream().filter(id -> !incoming.contains(id)).toList();
        require(roots.size() == 1, "expected one connected FLOW path (no cycles or disconnected nodes)");
        List<Spec> nodes = new ArrayList<>();
        List<Link> links = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        String id = roots.getFirst();
        for (;;) {
            require(visited.add(id), "FLOW cycle: " + id);
            nodes.add(candidates.get(id));
            Link edge = outgoing.get(id);
            if (edge == null) break;
            links.add(edge);
            id = edge.to();
        }
        require(nodes.size() == candidates.size() && links.size() == outgoing.size(),
            "expected one connected FLOW path (no cycles or disconnected nodes)");
        var nativePath = nodes.stream().map(Spec::component).toList();
        require(nativePath.equals(List.of(SOURCE, SINK)) || nativePath.equals(List.of(SOURCE, SQL, SINK)),
            "supported path is tFixedFlowInput → [tSqlRow →] tLogRow");
        validateFlowSchemas(nodes, links);
        return new Branch(List.copyOf(nodes), List.copyOf(links), anchor != null, List.copyOf(diffs));
    }

    private static List<Column> flowSchema(NodeType node, String id) {
        MetadataType table = null;
        for (Object raw : node.getMetadata()) {
            var metadata = (MetadataType) raw;
            if (!"FLOW".equals(metadata.getConnector())) continue;
            require(table == null && id.equals(metadata.getName()), "ambiguous or unsupported FLOW metadata: " + id);
            table = metadata;
        }
        require(table != null, "FLOW schema is missing: " + id);
        List<Map<String, Object>> columns = new ArrayList<>();
        for (Object raw : table.getColumn()) {
            var column = (ColumnType) raw;
            columns.add(Map.of("name", string(column.getName(), "native column name"),
                "type", string(column.getType(), "native column type"), "nullable", column.isNullable()));
        }
        return schema(columns);
    }

    private static void register(NodeType node, Map<String, NodeType> nodes, Set<String> names, Set<Cell> occupied) {
        String id = nodeId(node);
        require(names.add(fold(id)), "ambiguous existing node or Joblet port ID: " + id);
        if (nodes != null) nodes.put(id, node);
        occupied.add(new Cell(node.getPosX(), node.getPosY()));
    }

    private static String technicalName(List<?> params) {
        ElementParameterType id = parameter(params, "UNIQUE_NAME");
        return id == null ? null : id.getValue();
    }

    private static String nodeId(NodeType node) {
        return ref(technicalName(node.getElementParameter()), "native node ID");
    }

    private static void reserve(Set<String> names, String name) {
        if (name != null && !name.isBlank()) names.add(fold(name));
    }

    private static String fold(String name) { return name.toLowerCase(Locale.ROOT); }
}
