package dev.talend.mcp;

import static dev.talend.mcp.CreateJobGraph.*;
import static dev.talend.mcp.McpActivator.param;
import static dev.talend.mcp.McpActivator.quote;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.talend.designer.core.model.utils.emf.talendfile.ConnectionType;
import org.talend.designer.core.model.utils.emf.talendfile.ElementParameterType;
import org.talend.designer.core.model.utils.emf.talendfile.ElementValueType;
import org.talend.designer.core.model.utils.emf.talendfile.MetadataType;
import org.talend.designer.core.model.utils.emf.talendfile.NodeType;
import org.talend.designer.core.model.utils.emf.talendfile.ProcessType;
import org.talend.designer.core.model.utils.emf.talendfile.SubjobType;
import org.talend.designer.joblet.model.JobletProcess;

/** Plans guarded mutations of a single, closed repository design. No repository access here. */
final class EditJobGraph {
    private static final Pattern CODE_PARAMETER = Pattern.compile(
        "(?:^|_)(?:CODE|IMPORTS?|QUERY|CONDITION)(?:_|$)");
    private static final Pattern TABLE_LITERAL = Pattern.compile(
        "true|false|null|[-+]?[0-9]+(?:\\.[0-9]+)?[lLfFdD]?|\"(?:[^\"\\\\\\r\\n]|\\\\[btnfr\"\\\\])*\"");
    private static final Pattern GLOBAL_MAP = Pattern.compile("(?i)\\b(?:globalMap|getGlobalMap|globalMapGet)\\b");
    private static final Set<String> STRUCTURAL = Set.of("addNode", "setSchema", "connect");
    private static final String CODE_BATCH = "setSparkJavaCode";
    private static final Set<String> SPARK_BATCH = Set.of("insertSparkJava", "replaceSparkJoblet", "normalizeSparkJavaFlags", CODE_BATCH);
    static final int MAX_WIRE_BYTES = 128 * 1024;
    private static final int CODE_PAYLOAD_BYTES = MAX_WIRE_BYTES - "editJobGraph \n".length();

    record Request(String project, String id, String expectedRevision, int grid, boolean dryRun, boolean structural,
            List<Object> ops) {
        boolean sparkBatch() { return SPARK_BATCH.contains(Json.map(ops.getFirst()).get("op")); }
    }
    private record Slot(EObject object, EStructuralFeature field) {
        Object get() { return object.eGet(field); }
        void set(Object value) { object.eSet(field, value); }
    }
    private record Original(Object value, boolean set) {}
    private record Append(EStructuralFeature feature, List<EObject> additions) {
        @SuppressWarnings("unchecked")
        List<EObject> values(JobletProcess process) { return (List<EObject>) process.eGet(feature); }
    }

    static final class Changes {
        private final Map<Slot, Object> assignments = new LinkedHashMap<>();
        private final Map<Slot, Original> original = new LinkedHashMap<>();
        private final Map<NodeType, ElementParameterType> newLabels = new LinkedHashMap<>();
        private final List<Append> appends = new ArrayList<>();
        private JobletProcess joblet;
        final List<String> diffs = new ArrayList<>();

        private void put(EObject object, String field, Object value) {
            var slot = slot(object, field);
            require(!assignments.containsKey(slot), "conflicting edits to " + field);
            if (!value.equals(slot.get())) {
                original.put(slot, new Original(slot.get(), object.eIsSet(slot.field)));
                assignments.put(slot, value);
            }
        }

        void append(JobletProcess target, EStructuralFeature feature, List<?> additions) {
            if (additions.isEmpty()) return;
            require(joblet == null || joblet == target, "cannot mix structural edit targets");
            joblet = target;
            appends.add(new Append(feature, additions.stream().map(EObject.class::cast).toList()));
        }

        JobletProcess expectedJoblet(JobletProcess target) {
            require(joblet == target, "structural edit target changed before save");
            JobletProcess expected = EcoreUtil.copy(target);
            var copier = new EcoreUtil.Copier();
            for (var append : appends) append.values(expected).addAll(copier.copyAll(append.additions));
            copier.copyReferences();
            return expected;
        }

        boolean empty() { return assignments.isEmpty() && newLabels.isEmpty() && appends.isEmpty(); }

        void apply() {
            assignments.forEach(Slot::set);
            newLabels.forEach((node, label) -> node.getElementParameter().add(label));
            for (var append : appends) append.values(joblet).addAll(append.additions);
        }

        void revert() {
            for (var append : appends.reversed()) append.values(joblet).removeAll(append.additions);
            newLabels.forEach((node, label) -> node.getElementParameter().remove(label));
            original.forEach((slot, state) -> {
                if (state.set) slot.set(state.value);
                else slot.object.eUnset(slot.field);
            });
        }

        boolean matches() {
            return assignments.entrySet().stream().allMatch(entry -> entry.getValue().equals(entry.getKey().get()))
                && newLabels.entrySet().stream().allMatch(entry -> entry.getKey().getElementParameter().contains(entry.getValue()))
                && appends.stream().allMatch(append -> append.values(joblet).containsAll(append.additions));
        }
    }

    static Request parse(String payload) {
        require(payload.length() <= CODE_PAYLOAD_BYTES && payload.getBytes(StandardCharsets.UTF_8).length <= CODE_PAYLOAD_BYTES,
            "edit-job request is too large");
        Object parsed;
        try {
            parsed = Json.parse(payload);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("invalid graph edit JSON");
        }
        require(parsed instanceof Map<?, ?>, "graph edit must be an object");
        var args = Json.map(parsed);
        fields(args, "graph edit", "project", "item", "expectedRevision", "grid", "dryRun", "confirm", "ops");
        String project = identifier(args.get("project"), "project");
        String id = ref(args.get("item"), "item ID");
        boolean dryRun = bool(args, "dryRun", true);
        boolean confirm = bool(args, "confirm", false);
        require(dryRun || confirm, "write refused: pass dryRun=false and confirm=true explicitly");
        String revision = null;
        if (args.containsKey("expectedRevision")) {
            revision = string(args.get("expectedRevision"), "expectedRevision");
            require(revision.matches("[0-9a-f]{64}"), "invalid expectedRevision");
        }
        require(dryRun || revision != null, "expectedRevision is required for apply");
        int grid = args.containsKey("grid") ? integer(args.get("grid"), 1, 400, "grid") : 10;
        require(args.get("ops") instanceof List<?>, "graph operations must be an array");
        var ops = Json.list(args.get("ops"));
        require(!ops.isEmpty() && ops.size() <= 64, "expected 1–64 graph operations");
        require(ops.stream().allMatch(Map.class::isInstance), "graph operations must be objects");
        require(payload.length() <= 32_000 || (ops.size() == 1 && CODE_BATCH.equals(Json.map(ops.getFirst()).get("op"))),
            "edit-job request is too large");
        boolean structural = false;
        boolean ordinary = false;
        boolean sparkBatch = false;
        for (Object raw : ops) {
            String op = string(Json.map(raw).get("op"), "op");
            if (SPARK_BATCH.contains(op)) sparkBatch = true;
            else if (STRUCTURAL.contains(op)) structural = true;
            else ordinary = true;
        }
        require(!sparkBatch || ops.size() == 1, "Spark Batch operations must be submitted one at a time");
        require(!(structural && ordinary), "structural operations must be in a separate batch");
        return new Request(project, id, revision, grid, dryRun, structural, ops);
    }

    static Changes plan(ProcessType process, Request request, boolean spark) {
        require(!request.structural, "structural operations require a Spark Batch Joblet");
        Map<String, NodeType> nodes = new LinkedHashMap<>();
        Set<String> names = new HashSet<>();
        for (Object raw : process.getNode()) {
            var node = (NodeType) raw;
            var parameter = parameter(node.getElementParameter(), "UNIQUE_NAME");
            require(parameter != null && parameter.getValue() != null && !parameter.getValue().isBlank(), "unnamed node");
            String id = parameter.getValue();
            require(names.add(fold(id)), "ambiguous node ID: " + id);
            nodes.put(id, node);
        }
        List<ConnectionType> edges = new ArrayList<>();
        for (Object raw : process.getConnection()) {
            var edge = (ConnectionType) raw;
            edges.add(edge);
            if (edge.getLabel() != null) names.add(fold(edge.getLabel()));
            // Reserve even malformed/legacy technical names so we never introduce a collision with one.
            if (flow(edge)) {
                var p = parameter(edge.getElementParameter(), "UNIQUE_NAME");
                if (p != null && p.getValue() != null) names.add(fold(p.getValue()));
            }
        }

        var changes = new Changes();
        Set<String> touched = new HashSet<>();
        Map<String, String> renames = new LinkedHashMap<>();
        Map<String, List<Integer>> moves = new LinkedHashMap<>();
        for (Object raw : request.ops) {
            var op = Json.map(raw);
            String kind = string(op.get("op"), "op");
            if ("renameFlow".equals(kind)) {
                fields(op, kind, "op", "from", "to", "label", "name");
                String from = ref(op.get("from"), "source node ID");
                String to = ref(op.get("to"), "target node ID");
                String old = ref(op.get("label"), "original FLOW label");
                String next = identifier(op.get("name"), "new FLOW name");
                require(touched.add(kind + ":" + fold(old)), "duplicate FLOW edit: " + old);
                var candidates = edges.stream().filter(edge -> flow(edge) && fold(old).equals(fold(edge.getLabel()))).toList();
                require(candidates.size() == 1, "FLOW label not found or ambiguous: " + old);
                var edge = candidates.getFirst();
                require(old.equals(edge.getLabel()) && from.equals(edge.getSource()) && to.equals(edge.getTarget())
                    && nodes.containsKey(from) && nodes.containsKey(to), "FLOW endpoints or label do not match");
                var unique = parameter(edge.getElementParameter(), "UNIQUE_NAME");
                require(unique != null && old.equals(unique.getValue()), "FLOW label and UNIQUE_NAME disagree: " + old);
                if (!old.equals(next)) {
                    reserve(names, old, next);
                    addRename(renames, old, next);
                    changes.put(edge, "label", next);
                    changes.put(unique, "value", next);
                    if (spark && "tSqlRow".equals(nodes.get(to).getComponentName())) {
                        rewriteProjection(changes, nodes.get(to), edges, to, old, next);
                    }
                }
                changes.diffs.add(diff(kind, ",\"from\":" + quote(from) + ",\"to\":" + quote(to), quote(old), quote(next)));
                continue;
            }

            String id = ref(op.get("node"), "node ID");
            NodeType node = nodes.get(id);
            require(node != null, "node ID not found: " + id);
            require(touched.add(kind + ":" + id), "duplicate " + kind + " for " + id);
            String target = ",\"node\":" + quote(id);
            switch (kind) {
                case "setNodeLabel" -> {
                    fields(op, kind, "op", "node", "label");
                    String label = string(op.get("label"), "label");
                    require(label.matches("[^\\p{Cntrl}\\uD800-\\uDFFF\\ufffe\\uffff]{0,128}") && !label.contains("__"),
                        "label must be at most 128 printable characters without substitution tokens");
                    var parameter = parameter(node.getElementParameter(), "LABEL");
                    String before = parameter == null ? "" : parameter.getValue();
                    if (parameter == null && !label.isEmpty()) changes.newLabels.put(node, param("LABEL", "TEXT", label));
                    if (parameter != null) changes.put(parameter, "value", label);
                    changes.diffs.add(diff(kind, target, quote(before), quote(label)));
                }
                case "moveNode" -> {
                    fields(op, kind, "op", "node", "column", "row");
                    int x = integer(op.get("column"), 0, 10000 / request.grid, "column") * request.grid;
                    int y = integer(op.get("row"), 0, 10000 / request.grid, "row") * request.grid;
                    var after = List.of(x, y);
                    moves.put(id, after);
                    changes.put(node, "posX", x);
                    changes.put(node, "posY", y);
                    changes.diffs.add(diff(kind, target, List.of(node.getPosX(), node.getPosY()).toString(), after.toString()));
                }
                case "renameNode" -> {
                    fields(op, kind, "op", "node", "name");
                    String next = identifier(op.get("name"), "new node ID");
                    if (!id.equals(next)) {
                        reserve(names, id, next);
                        addRename(renames, id, next);
                        renameNode(changes, process, node, edges, id, next);
                    }
                    changes.diffs.add(diff(kind, target, quote(id), quote(next)));
                }
                default -> throw new IllegalArgumentException("unknown graph operation: " + kind);
            }
        }
        for (var move : moves.entrySet()) {
            for (var entry : nodes.entrySet()) {
                if (entry.getKey().equals(move.getKey())) continue;
                NodeType other = entry.getValue();
                require(!move.getValue().equals(moves.getOrDefault(entry.getKey(), List.of(other.getPosX(), other.getPosY()))),
                    "grid cell already occupied: " + entry.getKey());
            }
        }
        if (!renames.isEmpty()) checkReferences(changes, process, nodes, renames, spark);
        return changes;
    }

    private static void renameNode(Changes changes, ProcessType process, NodeType node, List<ConnectionType> edges,
            String old, String next) {
        changes.put(parameter(node.getElementParameter(), "UNIQUE_NAME"), "value", next);
        var shortName = parameter(node.getElementParameter(), "SHORT_UNIQUE_NAME");
        if (shortName != null && old.equals(shortName.getValue())) changes.put(shortName, "value", next);
        boolean outputMetadata = false;
        boolean metadataCollision = false;
        List<?> tables = node.getMetadata();
        for (Object raw : tables) {
            var meta = (MetadataType) raw;
            metadataCollision |= fold(next).equals(fold(meta.getName()));
            if (old.equals(meta.getName())) {
                require("FLOW".equals(meta.getConnector()) && !outputMetadata, "ambiguous or physical output metadata: " + old);
                changes.put(meta, "name", next);
                if (old.equals(meta.getLabel())) changes.put(meta, "label", next);
                outputMetadata = true;
            }
        }
        require(!outputMetadata || !metadataCollision, "metadata name collision: " + next);
        for (var edge : edges) {
            if (old.equals(edge.getSource())) {
                changes.put(edge, "source", next);
                String metaname = edge.getMetaname();
                if (flow(edge)) {
                    var matching = tables.stream().map(MetadataType.class::cast)
                        .filter(meta -> fold(metaname).equals(fold(meta.getName()))).toList();
                    require(metaname != null && !metaname.isBlank() && matching.size() == 1
                        && metaname.equals(matching.getFirst().getName()) && "FLOW".equals(matching.getFirst().getConnector()),
                        "metaname does not resolve uniquely to node FLOW metadata: " + metaname);
                }
                if (old.equals(metaname)) {
                    require(flow(edge), "metaname does not resolve uniquely to node FLOW metadata: " + old);
                    changes.put(edge, "metaname", next);
                }
            }
            if (old.equals(edge.getTarget())) changes.put(edge, "target", next);
        }
        for (Object raw : process.getSubjob()) {
            var subjob = (SubjobType) raw;
            var unique = parameter(subjob.getElementParameter(), "UNIQUE_NAME");
            if (unique != null && old.equals(unique.getValue())) changes.put(unique, "value", next);
        }
    }

    private static void rewriteProjection(Changes changes, NodeType node, List<ConnectionType> edges,
            String target, String old, String next) {
        long inputs = edges.stream().filter(edge -> target.equals(edge.getTarget()) && flow(edge)).count();
        var query = parameter(node.getElementParameter(), "SQL_QUERY");
        String value = query == null ? null : query.getValue();
        require(inputs == 1 && value != null && value.length() >= 2 && value.startsWith("\"") && value.endsWith("\""),
            "cannot prove a literal, single-input tSqlRow SQL reference");
        var matcher = PROJECTION.matcher(value.substring(1, value.length() - 1));
        require(matcher.matches() && old.equalsIgnoreCase(matcher.group(2)), "unsupported tSqlRow SQL reference to " + old);
        require(!mentions(matcher.group(1), old), "ambiguous tSqlRow SQL identifier: " + old);
        changes.put(query, "value", value.substring(0, 1 + matcher.start(2)) + next + "\"");
    }

    private static void checkReferences(Changes changes, ProcessType process, Map<String, NodeType> nodes,
            Map<String, String> renames, boolean spark) {
        for (NodeType node : nodes.values()) {
            require(node.getNodeData() == null && (node.getStringData() == null || node.getStringData().isBlank())
                && (node.getBinaryData() == null || node.getBinaryData().length == 0),
                "technical rename refused: graph contains an opaque component model");
        }
        for (var contents = process.eAllContents(); contents.hasNext();) {
            EObject object = contents.next();
            for (EAttribute attr : object.eClass().getEAllAttributes()) {
                if (!(object.eGet(attr) instanceof String value) || value.isBlank()) continue;
                var slot = new Slot(object, attr);
                if (object instanceof ElementParameterType parameter && "value".equals(attr.getName())) {
                    String name = parameter.getName();
                    if ("LABEL".equals(name) && parameter.eContainer() instanceof NodeType) continue;
                    // Raw code can construct a reference without spelling the old identifier. Only the
                    // deliberately supported literal Spark projection is rewritten, never arbitrary code.
                    if ((name != null && CODE_PARAMETER.matcher(name).find())
                        || "MEMO_JAVA".equals(parameter.getField()) || "MEMO_PERL".equals(parameter.getField())
                        || (GLOBAL_MAP.matcher(value).find() && !TABLE_LITERAL.matcher(value).matches())) {
                        require("\"\"".equals(value.strip())
                            || (spark && "SQL_QUERY".equals(name) && literalProjection(value)
                                && parameter.eContainer() instanceof NodeType node && "tSqlRow".equals(node.getComponentName())),
                            "technical rename refused: unsupported executable parameter " + name);
                    }
                }
                if (object instanceof ElementValueType entry && "value".equals(attr.getName())) {
                    boolean schemaColumn = "SCHEMA_COLUMN".equals(entry.getElementRef()) && value.matches("[A-Za-z_][A-Za-z0-9_]*");
                    require(schemaColumn || TABLE_LITERAL.matcher(value).matches(),
                        "technical rename refused: unsupported table expression");
                }
                Object newValue = changes.assignments.getOrDefault(slot, value);
                if (!(newValue instanceof String text)) continue;
                for (var rename : renames.entrySet()) {
                    String old = rename.getKey();
                    if (changes.assignments.containsKey(slot) && text.equals(rename.getValue()) && value.equals(old)) continue;
                    if (changes.assignments.containsKey(slot) && object instanceof ElementParameterType parameter
                        && "SQL_QUERY".equals(parameter.getName())) {
                        var query = PROJECTION.matcher(text.substring(1, text.length() - 1));
                        if (query.matches() && rename.getValue().equals(query.group(2)) && !mentions(query.group(1), old)) continue;
                    }
                    require(!mentions(text, old),
                        "unresolved or ambiguous reference to " + old + " in "
                            + object.eClass().getName() + "." + attr.getName());
                }
            }
        }
    }

    private static boolean literalProjection(String value) {
        return value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")
            && PROJECTION.matcher(value.substring(1, value.length() - 1)).matches();
    }

    private static boolean mentions(String value, String id) {
        // Also catches generated keys such as component_1_NB_LINE and prefixed struct names.
        return Pattern.compile("(?i)(?<![A-Za-z0-9])" + Pattern.quote(id) + "(?![A-Za-z0-9])").matcher(value).find();
    }

    private static void reserve(Set<String> names, String old, String newName) {
        require(!fold(old).equals(fold(newName)) && names.add(fold(newName)), "graph name collision: " + newName);
    }

    private static void addRename(Map<String, String> renames, String old, String next) {
        require(renames.putIfAbsent(old, next) == null, "ambiguous original graph name: " + old);
    }

    static ElementParameterType parameter(List<?> parameters, String name) {
        ElementParameterType found = null;
        for (Object raw : parameters) {
            var parameter = (ElementParameterType) raw;
            if (!name.equals(parameter.getName())) continue;
            require(found == null, "ambiguous native parameter " + name);
            found = parameter;
        }
        return found;
    }

    private static Slot slot(EObject object, String field) {
        return new Slot(object, object.eClass().getEStructuralFeature(field));
    }

    static String ref(Object value, String field) {
        String ref = string(value, field);
        require(ref.matches("[A-Za-z0-9_-]{1,128}"), "unsafe " + field);
        return ref;
    }

    private static boolean flow(ConnectionType edge) { return "FLOW".equals(edge.getConnectorName()); }
    private static String fold(String name) { return name == null ? "" : name.toLowerCase(Locale.ROOT); }

    static String diff(String kind, String identity, String before, String after) {
        return "{\"op\":" + quote(kind) + identity + ",\"before\":" + before + ",\"after\":" + after + "}";
    }
}
