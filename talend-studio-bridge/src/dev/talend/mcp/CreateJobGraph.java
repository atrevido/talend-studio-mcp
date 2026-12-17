package dev.talend.mcp;

import static dev.talend.mcp.McpActivator.quote;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import javax.lang.model.SourceVersion;

import org.eclipse.core.runtime.Path;
import org.eclipse.draw2d.geometry.Point;
import org.talend.core.GlobalServiceRegister;
import org.talend.core.model.components.IComponent;
import org.talend.core.model.general.Project;
import org.talend.core.model.metadata.MetadataColumn;
import org.talend.core.model.process.EConnectionType;
import org.talend.core.model.process.IElement;
import org.talend.core.model.properties.PropertiesFactory;
import org.talend.core.model.routines.RoutinesUtil;
import org.talend.core.repository.model.ProxyRepositoryFactory;
import org.talend.core.ui.component.ComponentsFactoryProvider;
import org.talend.designer.core.ICreateMRProcessService;
import org.talend.designer.core.model.utils.emf.talendfile.ProcessType;
import org.talend.designer.core.ui.editor.connections.Connection;
import org.talend.designer.core.ui.editor.nodecontainer.NodeContainer;
import org.talend.designer.core.ui.editor.nodes.Node;
import org.talend.designer.core.ui.editor.process.Process;
import org.talend.designer.mapreduce.mapRedProperties.MapRedPropertiesFactory;
import org.talend.repository.ProjectManager;

final class CreateJobGraph {
    private static final Set<String> TYPES = Set.of("id_String", "id_Integer", "id_Long", "id_Boolean");
    private static final Map<String, Object> SPARK_SETTINGS = Map.of(
        "DISTRIBUTION", "SPARK", "SPARK_MODE", "SPARK_LOCAL", "SPARK_VERSION", "SPARK_3_5_x",
        "SUPPORTED_SPARK_VERSION", "SPARK_3_5_x", "USE_DATASET_API", true);
    // This is a deliberately bounded projection, not a general SQL parser.
    static final Pattern PROJECTION = Pattern.compile(
        "(?i)SELECT +(\\*|[A-Za-z][A-Za-z0-9_]*(?: *, *[A-Za-z][A-Za-z0-9_]*)*) +FROM +([A-Za-z][A-Za-z0-9_]*)");

    record Column(String name, String type, boolean nullable) {}
    record Spec(String id, String component, int x, int y, List<Column> columns, Map<String, Object> params) {}
    record Link(String from, String to, String label) {}
    record Plan(String project, String label, boolean spark, boolean dryRun, List<Spec> nodes, List<Link> links) {}

    static Plan parse(String payload) {
        require(payload.length() <= 32_000, "create-job request is too large");
        var plan = Json.map(Json.parse(payload));
        fields(plan, "create-job", "project", "label", "kind", "nodes", "links", "dryRun", "confirm");
        boolean dryRun = bool(plan, "dryRun", true);
        boolean confirm = bool(plan, "confirm", false);
        require(dryRun || confirm, "write refused: pass dryRun=false and confirm=true explicitly");
        String project = identifier(plan.get("project"), "project");
        String label = identifier(plan.get("label"), "label");
        boolean spark = switch (string(plan.get("kind"), "kind")) {
            case "standard" -> false;
            case "sparkBatch" -> true;
            default -> throw new IllegalArgumentException("kind must be standard or sparkBatch");
        };
        var components = spark ? List.of("tFixedFlowInput", "tSqlRow", "tLogRow") : List.of("tFixedFlowInput", "tLogRow");
        var rawNodes = Json.list(plan.get("nodes"));
        var rawLinks = Json.list(plan.get("links"));
        require(rawNodes.size() == components.size() && rawLinks.size() == components.size() - 1,
            "expected the exact ordered Job path and one FLOW link between each pair");
        List<Spec> nodes = new ArrayList<>();
        List<Link> links = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (String component : components) {
            var raw = Json.map(rawNodes.get(nodes.size()));
            fields(raw, "node", "id", "component", "x", "y", "schema", "parameters");
            require(component.equals(raw.get("component")), "expected ordered component " + component);
            String id = uniqueIdentifier(raw.get("id"), names, "node id");
            int x = integer(raw.get("x"), 0, 10000, "x");
            int y = integer(raw.get("y"), 0, 10000, "y");
            var columns = schema(raw.get("schema"));
            nodes.add(new Spec(id, component, x, y, columns, parameters(component, raw.get("parameters"), columns)));
        }
        for (var rawLink : rawLinks) {
            var link = Json.map(rawLink);
            fields(link, "link", "from", "to", "label", "connector");
            String from = nodes.get(links.size()).id;
            String to = nodes.get(links.size() + 1).id;
            require(from.equals(link.get("from")) && to.equals(link.get("to")) && "FLOW".equals(link.get("connector")),
                "expected ordered FLOW link from " + from + " to " + to);
            links.add(new Link(from, to, uniqueIdentifier(link.get("label"), names, "flow label")));
        }
        validateFlowSchemas(nodes, links);
        return new Plan(project, label, spark, dryRun, nodes, links);
    }

    static List<Column> schema(Object value) {
        var schema = Json.list(value);
        require(!schema.isEmpty() && schema.size() <= 16, "schema must have 1–16 columns");
        List<Column> columns = new ArrayList<>();
        Set<String> columnNames = new HashSet<>();
        for (var rawColumn : schema) {
            var column = Json.map(rawColumn);
            fields(column, "column", "name", "type", "nullable");
            String name = uniqueIdentifier(column.get("name"), columnNames, "column name");
            String type = string(column.get("type"), "column type");
            require(TYPES.contains(type), "unsupported column type: " + type);
            columns.add(new Column(name, type, bool(column, "nullable", true)));
        }
        return List.copyOf(columns);
    }

    static Map<String, Object> parameters(String component, Object value, List<Column> columns) {
        var params = Json.map(value);
        switch (component) {
            case "tFixedFlowInput" -> {
                fields(params, component, "NB_ROWS", "VALUES");
                integer(params.get("NB_ROWS"), 1, 1000, "NB_ROWS");
                var values = Json.list(params.get("VALUES"));
                require(values.size() == columns.size(), "VALUES must contain one literal per schema column");
                for (int i = 0; i < columns.size(); i++) literal(columns.get(i), values.get(i));
            }
            case "tSqlRow" -> {
                fields(params, component, "SQL_QUERY");
                require(string(params.get("SQL_QUERY"), "SQL_QUERY").length() <= 1500, "SQL_QUERY is too long");
            }
            case "tLogRow" -> {
                fields(params, component, "PRINT_HEADER");
                require(params.get("PRINT_HEADER") instanceof Boolean, "PRINT_HEADER must be a boolean");
            }
            default -> throw new IllegalArgumentException("unsupported native component: " + component);
        }
        return params;
    }

    static void validateFlowSchemas(List<Spec> nodes, List<Link> links) {
        if (nodes.size() == 3) {
            var query = PROJECTION.matcher((String) nodes.get(1).params.get("SQL_QUERY"));
            require(query.matches() && links.getFirst().label.equals(query.group(2)),
                "SQL_QUERY must be a simple SELECT projection FROM the first FLOW label");
            List<Column> source = nodes.getFirst().columns;
            List<Column> projected = query.group(1).equals("*") ? source : new ArrayList<>();
            if (!query.group(1).equals("*")) {
                for (String name : query.group(1).split(" *, *")) {
                    projected.add(source.stream().filter(column -> column.name.equals(name)).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("unknown SQL projection column: " + name)));
                }
            }
            require(nodes.get(1).columns.equals(projected), "tSqlRow schema must match its projection, in order");
        }
        require(nodes.getLast().columns.equals(nodes.get(nodes.size() - 2).columns),
            "tLogRow schema must match its incoming FLOW schema");
    }

    static String create(Plan plan) throws Exception {
        Project project = ProjectManager.getInstance().getCurrentProject();
        require(project != null && plan.project.equals(project.getTechnicalLabel()), "requested project is not current in Studio");
        var factory = ProxyRepositoryFactory.getInstance();
        require(!factory.isUserReadOnlyOnCurrentProject(), "current project is read-only");
        refuseExisting(project, plan.label);
        var properties = PropertiesFactory.eINSTANCE;
        var item = plan.spark ? MapRedPropertiesFactory.eINSTANCE.createMapReduceProcessItem() : properties.createProcessItem();
        var property = properties.createProperty();
        property.setLabel(plan.label);
        property.setDisplayName(plan.label);
        property.setVersion("0.1");
        property.setStatusCode("");
        item.setProperty(property);
        if (plan.spark) property.getAdditionalProperties().put("FRAMEWORK", "Spark");
        String family = plan.spark ? "SPARK" : "DI";
        List<IComponent> palette = palette(plan.nodes, plan.spark);
        if (plan.dryRun) return "{\"ok\":true,\"dryRun\":true,\"applied\":false}";
        property.setId(factory.getNextId());
        var context = factory.getRepositoryContext();
        require(context != null && context.getUser() != null, "Studio repository user is unavailable");
        property.setAuthor(context.getUser());
        Process model = plan.spark
            ? GlobalServiceRegister.getDefault().getService(ICreateMRProcessService.class).createSparkProcess(property)
            : new Process(property);
        try {
            require(model != null && family.equals(model.getComponentsType()), "designer created the wrong Job model");
            model.setRoutineDependencies(RoutinesUtil.createDependenciesInPreference());
            item.setProcess(design(model, plan.nodes, plan.links, plan.spark, palette));
        } finally {
            if (model != null) model.dispose();
        }
        // Validate again immediately before the single native repository create; never copy or save over another job.
        refuseExisting(project, plan.label);
        require(factory.isNameAvailable(project, item, plan.label), "target already exists or name is unavailable: " + plan.label);
        String identity = "{\"id\":" + quote(property.getId()) + ",\"label\":" + quote(plan.label)
            + ",\"project\":" + quote(plan.project) + ",\"version\":\"0.1\",\"type\":"
            + quote(item.getClass().getSimpleName()) + "}";
        try {
            factory.create(project, item, Path.EMPTY);
        } catch (Exception | LinkageError failure) {
            // The repository call may have written one or both resources before it threw.
            return "{\"ok\":false,\"applied\":\"unknown\",\"newItem\":" + identity
                + ",\"error\":" + quote(String.valueOf(failure)) + "}";
        }
        return "{\"ok\":true,\"dryRun\":false,\"applied\":true,\"newItem\":" + identity + "}";
    }

    private static void refuseExisting(Project project, String label) throws Exception {
        var folder = ProjectManager.getInstance().getResourceProject(project.getEmfProject());
        require(folder != null && folder.isAccessible() && folder.getLocation() != null, "current project is not accessible");
        var target = Pattern.compile(Pattern.quote(label) + "_[0-9]+\\.[0-9]+\\.(?:item|properties|screenshot)",
            Pattern.CASE_INSENSITIVE);
        // Repository enumeration/name checks can lazily create missing folders. Preview only reads filenames.
        // ponytail: scan both Job directories for the narrow root-only creation API, no repository index.
        for (String root : List.of("process", "process_mr")) {
            var jobs = folder.getLocation().append(root).toFile().toPath();
            if (Files.notExists(jobs)) continue;
            require(!Files.isSymbolicLink(jobs) && Files.isDirectory(jobs), "unsafe Job directory: " + root);
            try (var paths = Files.walk(jobs)) {
                require(paths.noneMatch(path -> target.matcher(path.getFileName().toString()).matches()),
                    "target Job resources already exist: " + label);
            }
        }
    }

    private static List<IComponent> palette(List<Spec> specs, boolean spark) {
        var components = ComponentsFactoryProvider.getInstance();
        require(!components.isInitializing(), "Studio component registry is still initializing");
        String family = spark ? "SPARK" : "DI";
        List<IComponent> result = new ArrayList<>();
        for (var spec : specs) {
            IComponent component = components.get(spec.component, family);
            require(component != null && family.equals(component.getType()), "native component is not available: " + spec.component);
            result.add(component);
        }
        if (spark) {
            require(components.get("tSparkConfiguration", "SPARK") != null
                && GlobalServiceRegister.getDefault().isServiceRegistered(ICreateMRProcessService.class),
                "native Spark Batch job support is unavailable");
        }
        return result;
    }

    /** Serialize only the branch in a detached native Spark designer, never load or save the target Joblet here. */
    static ProcessType sparkBranch(List<Spec> specs, List<Link> links) throws Exception {
        var palette = palette(specs, true);
        var item = MapRedPropertiesFactory.eINSTANCE.createMapReduceProcessItem();
        var property = PropertiesFactory.eINSTANCE.createProperty();
        property.setId("_mcp_graph_scratch");
        property.setLabel("McpGraphScratch");
        property.setVersion("0.1");
        property.getAdditionalProperties().put("FRAMEWORK", "Spark");
        item.setProperty(property);
        Process model = GlobalServiceRegister.getDefault().getService(ICreateMRProcessService.class).createSparkProcess(property);
        try {
            require(model != null && "SPARK".equals(model.getComponentsType()), "designer created the wrong Spark model");
            return design(model, specs, links, true, palette);
        } finally {
            if (model != null) model.dispose();
        }
    }

    private static ProcessType design(Process model, List<Spec> specs, List<Link> links, boolean spark,
            List<IComponent> palette) {
        if (spark) SPARK_SETTINGS.forEach((key, value) -> set(model, key, value));
        List<Node> nodes = new ArrayList<>();
        for (var spec : specs) {
            Node node = new Node(palette.get(nodes.size()), model, spec.id);
            require(spec.id.equals(node.getUniqueName()), "designer changed node id: " + spec.id);
            node.setLocation(new Point(spec.x, spec.y));
            var table = node.getMetadataFromConnector("FLOW");
            require(table != null, "native FLOW schema is unavailable: " + spec.id);
            table.setLabel(spec.id);
            table.setTableName(spec.id);
            table.getListColumns().clear();
            for (var column : spec.columns) {
                var nativeColumn = new MetadataColumn();
                nativeColumn.setLabel(column.name);
                nativeColumn.setTalendType(column.type);
                nativeColumn.setNullable(column.nullable);
                nativeColumn.setLength(-1);
                nativeColumn.setPrecision(-1);
                nativeColumn.setUsefulColumn(true);
                table.getListColumns().add(nativeColumn);
            }
            // An existing source is represented only to create its native FLOW; its scratch node is discarded.
            if (spec.params != null) switch (spec.component) {
                case "tFixedFlowInput" -> {
                    set(node, "USE_SINGLEMODE", true);
                    set(node, "NB_ROWS", spec.params.get("NB_ROWS").toString());
                    var values = Json.list(spec.params.get("VALUES"));
                    List<Map<String, String>> entries = new ArrayList<>();
                    for (int i = 0; i < values.size(); i++) {
                        var column = spec.columns.get(i);
                        entries.add(Map.of("SCHEMA_COLUMN", column.name, "VALUE", literal(column, values.get(i))));
                    }
                    set(node, "VALUES", entries);
                }
                case "tSqlRow" -> {
                    set(node, "SQL_CONTEXT", "SparkSession");
                    set(node, "SQL_QUERY", quote((String) spec.params.get("SQL_QUERY")));
                }
                case "tLogRow" -> set(node, "PRINT_HEADER", spec.params.get("PRINT_HEADER"));
                default -> throw new IllegalStateException(spec.component);
            }
            model.addNodeContainer(new NodeContainer(node));
            nodes.add(node);
        }
        for (int i = 0; i < links.size(); i++) {
            var link = links.get(i);
            Node from = nodes.get(i);
            Node to = nodes.get(i + 1);
            var out = from.getConnectorFromName("FLOW");
            var in = to.getConnectorFromName("FLOW");
            require(out != null && in != null && out.getMaxLinkOutput() != 0 && in.getMaxLinkInput() != 0,
                "native FLOW connector is unavailable: " + link.label);
            new Connection(from, to, EConnectionType.FLOW_MAIN, "FLOW", link.from, link.label, false);
        }
        model.checkStartNodes();
        ProcessType design = model.getProcessTypeSnapshot();
        require(design.getNode().size() == nodes.size() && design.getConnection().size() == links.size(),
            "native designer snapshot does not contain all nodes and links");
        return design;
    }

    private static String literal(Column column, Object value) {
        return switch (column.type) {
            case "id_String" -> {
                require(value instanceof String text && text.matches("[\\x20-\\x7e]{0,256}"),
                    "VALUES requires an ASCII string literal for " + column.name);
                yield quote((String) value);
            }
            case "id_Integer" -> Integer.toString(integer(value, Integer.MIN_VALUE, Integer.MAX_VALUE, column.name));
            case "id_Long" -> {
                require(value instanceof Long n && n >= -9_007_199_254_740_991L && n <= 9_007_199_254_740_991L,
                    "VALUES requires a safe integer literal for " + column.name);
                yield value + "L";
            }
            case "id_Boolean" -> {
                require(value instanceof Boolean, "VALUES requires a boolean literal for " + column.name);
                yield value.toString();
            }
            default -> throw new IllegalStateException(column.type);
        };
    }

    private static void set(IElement element, String name, Object value) {
        var param = element.getElementParameter(name);
        require(param != null, "missing native parameter: " + name);
        param.setValue(value);
    }

    static String string(Object value, String field) {
        require(value instanceof String, field + " must be a string");
        return (String) value;
    }

    static String identifier(Object value, String field) {
        String name = string(value, field);
        require(name.matches("[A-Za-z][A-Za-z0-9_]{0,62}") && !SourceVersion.isKeyword(name), "unsafe " + field);
        return name;
    }

    static String uniqueIdentifier(Object value, Set<String> seen, String field) {
        String name = identifier(value, field);
        require(seen.add(name.toLowerCase(Locale.ROOT)), "duplicate " + field + ": " + name);
        return name;
    }

    static int integer(Object value, int min, int max, String field) {
        require(value instanceof Long n && n >= min && n <= max, field + " must be an integer in [" + min + ", " + max + "]");
        return ((Long) value).intValue();
    }

    static boolean bool(Map<String, Object> map, String field, boolean fallback) {
        if (!map.containsKey(field)) return fallback;
        require(map.get(field) instanceof Boolean, field + " must be a boolean");
        return (Boolean) map.get(field);
    }

    static void fields(Map<String, Object> obj, String what, String... allowed) {
        require(Set.of(allowed).containsAll(obj.keySet()), "unknown field in " + what);
    }

    static void require(boolean valid, String reason) {
        if (!valid) throw new IllegalArgumentException(reason);
    }
}
