package dev.talend.mcp;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IFolder;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.Platform;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.impl.ResourceSetImpl;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.eclipse.draw2d.geometry.Point;
import org.eclipse.gef.palette.CreationToolEntry;
import org.eclipse.gef.palette.PaletteContainer;
import org.eclipse.gef.palette.PaletteDrawer;
import org.eclipse.gef.tools.CreationTool;
import org.eclipse.gef.ui.palette.PaletteViewer;
import org.eclipse.gef.palette.PaletteEntry;
import org.eclipse.jface.operation.IRunnableWithProgress;
import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.ui.IEditorInput;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IEditorReference;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IWorkbench;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.PlatformUI;
import org.osgi.framework.BundleActivator;
import org.osgi.framework.BundleContext;
import org.talend.core.model.general.ConnectionBean;
import org.talend.core.model.general.Project;
import org.talend.core.model.properties.Item;
import org.talend.core.model.properties.ItemState;
import org.talend.core.model.properties.JobletProcessItem;
import org.talend.core.model.properties.ProcessItem;
import org.talend.core.model.properties.User;
import org.talend.core.model.repository.ERepositoryObjectType;
import org.talend.core.model.repository.IRepositoryEditorInput;
import org.talend.core.model.repository.IRepositoryViewObject;
import org.talend.core.repository.model.ProxyRepositoryFactory;
import org.talend.designer.core.IMultiPageTalendEditor;
import org.talend.designer.core.model.utils.emf.talendfile.ContextParameterType;
import org.talend.designer.core.model.utils.emf.talendfile.ContextType;
import org.talend.designer.core.model.utils.emf.talendfile.ElementParameterType;
import org.talend.designer.core.model.utils.emf.talendfile.NodeType;
import org.talend.designer.core.model.utils.emf.talendfile.ProcessType;
import org.talend.designer.core.model.utils.emf.talendfile.TalendFileFactory;
import org.talend.designer.core.model.utils.emf.talendfile.TalendFilePackage;
import org.talend.designer.core.ui.AbstractMultiPageTalendEditor;
import org.talend.designer.core.ui.editor.AbstractTalendEditor;
import org.talend.core.model.components.IComponent;
import org.talend.core.model.process.IProcess2;
import org.talend.designer.core.ui.editor.ProcessEditorInput;
import org.talend.designer.core.ui.editor.cmd.CreateNodeContainerCommand;
import org.talend.designer.core.ui.editor.nodecontainer.NodeContainer;
import org.talend.designer.core.ui.editor.nodes.Node;
import org.talend.designer.core.ui.editor.palette.TalendCombinedTemplateCreationEntry;
import org.talend.designer.core.ui.editor.process.Process;
import org.talend.designer.joblet.model.JobletProcess;
import org.talend.designer.joblet.ui.editor.JobletEditorInput;
import org.talend.designer.mapreduce.editor.MapRedProcessEditorInput;
import org.talend.designer.mapreduce.mapRedProperties.MapReduceProcessItem;
import org.talend.designer.sparkjoblet.model.sparkJobletProperties.SparkJobletProcessItem;
import org.talend.designer.joblet.ui.editor.JobletTalendEditorPaletteFactory;
import org.talend.designer.runprocess.ProcessorUtilities;
import org.talend.designer.sparkjoblet.ui.editors.SparkJobletTalendEditorPaletteFactory;
import org.talend.repository.ProjectManager;
import org.talend.repository.ui.login.LoginHelper;
import org.talend.repository.ui.wizards.exportjob.handler.BuildJobHandler;
import org.talend.repository.ui.wizards.exportjob.scriptsmanager.JobScriptsManager.ExportChoice;

/**
 * Started by the OSGi framework, before the workbench. Serves a line protocol
 * on loopback so a local MCP server reads the live Studio model without
 * accessibility or GUI clicks.
 */
public final class McpActivator implements BundleActivator {

    private static final int DEFAULT_PORT = 47531;
    private static String version = "unknown";

    @Override
    public void start(BundleContext context) {
        version = context.getBundle().getVersion().toString();
        Thread thread = new Thread(McpActivator::serve, "talend-mcp-bridge");
        thread.setDaemon(true);
        thread.start();
    }

    @Override
    public void stop(BundleContext context) {
        // The socket closes with the JVM; nothing to unwind.
    }

    private static void serve() {
        Path home = Paths.get(System.getProperty("user.home"), ".talend-mcp");
        try {
            Files.createDirectories(home);
            int port = Integer.getInteger("talend.mcp.port", DEFAULT_PORT);
            try (ServerSocket server = new ServerSocket()) {
                server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 50);
                Files.writeString(home.resolve("port"), Integer.toString(server.getLocalPort()));
                log(home, "listening on 127.0.0.1:" + server.getLocalPort());
                while (true) {
                    Socket socket = server.accept();
                    Thread client = new Thread(() -> handle(socket), "talend-mcp-client");
                    client.setDaemon(true);
                    client.start();
                }
            }
        } catch (Exception failure) {
            log(home, "fatal: " + failure);
        }
    }

    // Count the actual UTF-8 frame before trim, including leading whitespace and LF/CRLF.
    static String readCommand(InputStream input) throws IOException {
        var line = new ByteArrayOutputStream();
        long bytes = 0;
        boolean edit = false;
        for (;;) {
            int b = input.read();
            if (b >= 0) bytes++;
            if (edit && bytes > EditJobGraph.MAX_WIRE_BYTES) throw new IllegalArgumentException("edit-job request is too large");
            if (b < 0 || b == '\n' || b == '\r') {
                if (edit && (b < 0 || b == '\r' && (bytes == EditJobGraph.MAX_WIRE_BYTES || input.read() != '\n')))
                    throw new IllegalArgumentException("invalid edit-job frame");
                if (b < 0 && bytes == 0) return null;
                if (edit) return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(line.toByteArray())).toString().trim();
                return line.toString(StandardCharsets.UTF_8).trim();
            }
            if (line.size() == 0 && b <= ' ') continue;
            line.write(b);
            if (line.size() == "editJobGraph ".length())
                edit = "editJobGraph ".equals(line.toString(StandardCharsets.UTF_8));
        }
    }

    private static void handle(Socket socket) {
        try (Socket open = socket;
             var in = new BufferedInputStream(open.getInputStream())) {
            OutputStream out = open.getOutputStream();
            String line;
            try {
                line = readCommand(in);
            } catch (IllegalArgumentException | java.nio.charset.CharacterCodingException invalid) {
                out.write("{\"ok\":false,\"applied\":false,\"error\":\"invalid or oversized bridge frame\"}\n".getBytes(StandardCharsets.UTF_8));
                return;
            }
            if (line == null) return;
            String response = dispatch(line);
            out.write((response + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Exception failure) {
            log(Paths.get(System.getProperty("user.home"), ".talend-mcp"), "request failed: " + failure);
        }
    }

    private static String dispatch(String request) {
        try {
            if (request.equals("ping") || request.equals("info")) {
                return "{\"ok\":true,\"bridge\":\"talend-mcp\",\"version\":" + quote(version)
                    + ",\"product\":" + quote(product()) + ",\"workspace\":" + quote(workspace())
                    + ",\"pid\":" + ProcessHandle.current().pid() + "}";
            }
            if (request.equals("projects")) {
                return projects();
            }
            if (request.equals("controls")) {
                return controls();
            }
            if (request.equals("pressLogin")) {
                return pressLogin();
            }
            if (request.equals("shells")) {
                return shells();
            }
            if (request.startsWith("closeShell")) {
                return closeShell(request.substring(10).trim());
            }
            if (request.equals("state")) {
                return state();
            }
            if (request.startsWith("diagComponents")) {
                return diagComponents(request.substring(14).trim());
            }
            if (request.equals("items")) {
                return items();
            }
            if (request.startsWith("open")) {
                return open(request.substring(4).trim());
            }
            if (request.startsWith("projectBuild ")) {
                return build(request.substring("projectBuild ".length()), true);
            }
            if (request.startsWith("build")) {
                return build(request.substring(5).trim(), false);
            }
            if (request.startsWith("dump")) {
                return dump(request.substring(4).trim());
            }
            if (request.startsWith("dirty")) {
                return dirty(request.substring(5).trim());
            }
            if (request.startsWith("poms")) {
                return poms(request.substring(4).trim());
            }
            if (request.startsWith("extractSource")) {
                return extractSource(request.substring(13).trim());
            }
            if (request.startsWith("fillJoblet")) {
                return fillJoblet(request.substring(10).trim());
            }
            if (request.startsWith("createJob ")) {
                return createJob(request.substring(10).trim());
            }
            if (request.startsWith("createJobGraph ")) {
                return createJobGraph(request.substring("createJobGraph ".length()));
            }
            if (request.startsWith("editJobGraph ")) {
                return editJobGraph(request.substring("editJobGraph ".length()));
            }
            if (request.startsWith("routineRead ") || request.startsWith("routineWrite ")
                || request.startsWith("routineStatus ")) {
                return StudioRoutine.dispatch(request, McpActivator::withGraphWriteGate);
            }
            if (request.startsWith("setProcessParam")) {
                return setProcessParam(request.substring(16).trim());
            }
            if (request.startsWith("setNodeCode")) {
                return setNodeCode(request.substring(11).trim());
            }
            if (request.startsWith("cloneJoblet")) {
                return cloneJoblet(request.substring(11).trim());
            }
            if (request.startsWith("createJoblet")) {
                return createJoblet(request.substring(12).trim());
            }
            if (request.startsWith("jobletNodes")) {
                return jobletNodes(request.substring(11).trim());
            }
            if (request.startsWith("rebindJoblet")) {
                return rebindJoblet(request.substring(12).trim());
            }
            if (request.startsWith("copyItem")) {
                return copyItem(request.substring(8).trim());
            }
            if (request.startsWith("deleteItem")) {
                return deleteItem(request.substring(10).trim());
            }
            if (request.startsWith("apply")) {
                return apply(request.substring(5).trim());
            }
            if (request.startsWith("probeInsert")) {
                return probeInsert(request.substring(11).trim());
            }
            if (request.startsWith("palette")) {
                return palette(request.substring(7).trim());
            }
            if (request.startsWith("close")) {
                return close(request.substring(5).trim());
            }
            if (request.startsWith("login")) {
                return login(request.substring(5).trim());
            }
            return "{\"ok\":false,\"error\":" + quote("unknown command: " + request) + "}";
        } catch (Throwable failure) {
            return "{\"ok\":false,\"error\":" + quote(String.valueOf(failure)) + "}";
        }
    }

    private static List<ERepositoryObjectType> repositoryTypes() {
        List<ERepositoryObjectType> types = new ArrayList<>();
        for (Object raw : ERepositoryObjectType.values()) {
            if (raw instanceof ERepositoryObjectType type) {
                types.add(type);
            }
        }
        return types;
    }


    private static IRepositoryViewObject findObjectById(String id) throws Exception {
        ProxyRepositoryFactory factory = ProxyRepositoryFactory.getInstance();
        for (ERepositoryObjectType type : repositoryTypes()) {
            List<IRepositoryViewObject> objects;
            try {
                objects = factory.getAll(type);
            } catch (Exception problem) {
                continue;
            }
            for (IRepositoryViewObject object : objects) {
                if (object.getId().equals(id)) {
                    return object;
                }
            }
        }
        throw new IllegalStateException("item id not found: " + id);
    }

    private static IRepositoryViewObject findObject(String wanted) throws Exception {
        ProxyRepositoryFactory factory = ProxyRepositoryFactory.getInstance();
        List<IRepositoryViewObject> loose = new ArrayList<>();
        for (ERepositoryObjectType type : repositoryTypes()) {
            List<IRepositoryViewObject> objects;
            try {
                objects = factory.getAll(type);
            } catch (Exception problem) {
                continue;
            }
            for (IRepositoryViewObject object : objects) {
                if (object.getId().equals(wanted) || object.getLabel().equalsIgnoreCase(wanted)) {
                    return object;
                }
                if (object.getLabel().toLowerCase().contains(wanted.toLowerCase())) {
                    loose.add(object);
                }
            }
        }
        if (loose.size() == 1) {
            return loose.get(0);
        }
        if (loose.size() > 1) {
            StringBuilder names = new StringBuilder();
            for (IRepositoryViewObject object : loose) {
                if (names.length() > 0) {
                    names.append(", ");
                }
                names.append(object.getLabel());
            }
            throw new IllegalStateException("ambiguous item: " + wanted + " -> " + names);
        }
        throw new IllegalStateException("item not found: " + wanted);
    }

    private static String open(String wanted) throws Exception {
        if (wanted.isEmpty()) {
            return "{\"ok\":false,\"error\":\"open needs an item label or id\"}";
        }
        if (writeInProgress) {
            return "{\"ok\":false,\"error\":\"write in progress; retry after it finishes\"}";
        }
        return ui(() -> {
            if (writeInProgress) {
                return "{\"ok\":false,\"error\":\"write in progress; retry after it finishes\"}";
            }
            IRepositoryViewObject object = findObject(wanted);
            IWorkbenchPage page = PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage();
            IEditorPart editor = openGuiEditor(object, page, item -> new MapRedProcessEditorInput(item, true));
            return "{\"ok\":true,\"opened\":" + quote(object.getLabel())
                + ",\"version\":" + quote(object.getVersion())
                + ",\"editor\":" + quote(editor.getTitle()) + "}";
        });
    }





    private static void collectControls(Control control, String path, List<String> out) {
        String text = "";
        if (control instanceof Button button) {
            text = button.getText() == null ? "" : button.getText();
            out.add(quote(path + "/Button[" + text + "] enabled=" + button.isEnabled()));
        } else if (control instanceof org.eclipse.swt.widgets.Label label) {
            text = label.getText() == null ? "" : label.getText();
            if (!text.isEmpty()) {
                out.add(quote(path + "/Label[" + text + "]"));
            }
        }
        if (control instanceof Composite composite) {
            for (Control child : composite.getChildren()) {
                collectControls(child, path + "/" + control.getClass().getSimpleName(), out);
            }
        }
    }

    private static String controls() throws Exception {
        return ui(() -> {
            List<String> out = new ArrayList<>();
            for (Shell shell : Display.getDefault().getShells()) {
                if (shell.isDisposed() || !shell.isVisible()) {
                    continue;
                }
                out.add(quote("shell: " + shell.getText()));
                for (Control child : shell.getChildren()) {
                    collectControls(child, "shell", out);
                }
            }
            return "{\"ok\":true,\"controls\":[" + String.join(",", out) + "]}";
        });
    }

    private static Button findButton(Composite composite, String... labels) {
        for (Control child : composite.getChildren()) {
            if (child instanceof Button button) {
                String text = button.getText() == null ? "" : button.getText().trim();
                for (String label : labels) {
                    if (text.equalsIgnoreCase(label)) {
                        return button;
                    }
                }
            }
            if (child instanceof Composite nested) {
                Button found = findButton(nested, labels);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static String pressLogin() throws Exception {
        return ui(() -> {
            List<String> seen = new ArrayList<>();
            for (Shell shell : Display.getDefault().getShells()) {
                if (shell.isDisposed() || !shell.isVisible()) {
                    continue;
                }
                String shellTitle = shell.getText() == null ? "" : shell.getText().toLowerCase(Locale.ROOT);
                seen.add(quote(shell.getText()));
                if (!shellTitle.contains("talend")) {
                    continue;
                }
                for (String label : new String[] { "Open", "Connect", "OK", "Finish", "Next" }) {
                    Button button = findButton(shell, label);
                    if (button != null && button.isEnabled()) {
                        org.eclipse.swt.widgets.Event event = new org.eclipse.swt.widgets.Event();
                        event.widget = button;
                        button.notifyListeners(SWT.Selection, event);
                        return "{\"ok\":true,\"pressed\":" + quote(label)
                            + ",\"shell\":" + quote(shell.getText()) + "}";
                    }
                }
                shell.traverse(SWT.TRAVERSE_RETURN);
                return "{\"ok\":true,\"pressed\":\"return\",\"shell\":" + quote(shell.getText()) + "}";
            }
            return "{\"ok\":false,\"error\":\"no visible shell\",\"seen\":[" + String.join(",", seen) + "]}";
        });
    }

    private static String shells() throws Exception {
        return ui(() -> {
            List<String> titles = new ArrayList<>();
            for (Shell shell : Display.getDefault().getShells()) {
                if (!shell.isDisposed() && shell.isVisible()) {
                    titles.add(quote(shell.getText()));
                }
            }
            return "{\"ok\":true,\"shells\":[" + String.join(",", titles) + "]}";
        });
    }

    private static String closeShell(String wanted) throws Exception {
        if (wanted.isEmpty()) {
            return "{\"ok\":false,\"error\":\"closeShell needs a title substring\"}";
        }
        return ui(() -> {
            int closed = 0;
            List<String> seen = new ArrayList<>();
            for (Shell shell : Display.getDefault().getShells()) {
                if (shell.isDisposed() || !shell.isVisible()) {
                    continue;
                }
                String title = shell.getText() == null ? "" : shell.getText();
                seen.add(quote(title));
                if (title.toLowerCase(Locale.ROOT).contains(wanted.toLowerCase(Locale.ROOT))) {
                    shell.close();
                    closed++;
                }
            }
            return "{\"ok\":true,\"closed\":" + closed + ",\"seen\":[" + String.join(",", seen) + "]}";
        });
    }

    private static String state() {
        boolean workbench = false;
        int windows = 0;
        int editors = 0;
        String workbenchError = null;
        try {
            IWorkbench instance = PlatformUI.getWorkbench();
            workbench = true;
            windows = instance.getWorkbenchWindows().length;
            for (IWorkbenchWindow window : instance.getWorkbenchWindows()) {
                editors += window.getPages().length == 0 ? 0 : window.getPages()[0].getEditorReferences().length;
            }
        } catch (Throwable problem) {
            workbenchError = String.valueOf(problem);
        }
        String project = null;
        try {
            project = ProjectManager.getInstance().getCurrentProject().getTechnicalLabel();
        } catch (Throwable ignored) {
            // Not logged in yet.
        }
        boolean display = Display.getCurrent() != null || Display.getDefault() != null;
        return "{\"ok\":true,\"workbench\":" + workbench
            + ",\"windows\":" + windows
            + ",\"editors\":" + editors
            + ",\"display\":" + display
            + ",\"project\":" + quote(project)
            + ",\"writeInProgress\":" + writeInProgress
            + ",\"workbenchError\":" + quote(workbenchError) + "}";
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(hash.length * 2);
            for (byte value : hash) {
                out.append(String.format("%02x", value));
            }
            return out.toString();
        } catch (Exception problem) {
            return null;
        }
    }

    static String modelRevision(Item item) {
        Resource resource = designResource(item);
        if (resource == null) {
            return null;
        }
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            resource.save(out, Collections.emptyMap());
            return sha256Hex(out.toString(StandardCharsets.UTF_8));
        } catch (Exception problem) {
            return null;
        }
    }

    private static final class Op {
        String kind;
        String group;
        String node;
        String name;
        String type;
        String value;
        String before;

        String diff(String label) {
            return "{\"item\":" + quote(label)
                + ",\"op\":" + quote(kind)
                + ",\"group\":" + quote(group)
                + ",\"node\":" + quote(node)
                + ",\"name\":" + quote(name)
                + ",\"before\":" + quote(mask(name, before))
                + ",\"after\":" + quote(mask(name, value)) + "}";
        }
    }

    private static final class PlanItem {
        IRepositoryViewObject object;
        Item item;
        ProcessType process;
        List<Op> ops;
    }

    private static final java.util.regex.Pattern SECRET_NAME =
        java.util.regex.Pattern.compile("(?i)pass(word)?|secret|token|keytab|credential|private.?key");

    private static String mask(String name, String value) {
        if (value == null || value.isEmpty() || name == null) {
            return value;
        }
        return SECRET_NAME.matcher(name).find() ? "***" : value;
    }

    private static ContextType findContext(ProcessType process, String group) {
        for (Object raw : process.getContext()) {
            ContextType context = (ContextType) raw;
            if (group == null || group.isEmpty() || group.equals(context.getName())) {
                return context;
            }
        }
        return null;
    }

    private static ContextParameterType findContextParameter(ContextType context, String name) {
        for (Object raw : context.getContextParameter()) {
            ContextParameterType parameter = (ContextParameterType) raw;
            if (name.equals(parameter.getName())) {
                return parameter;
            }
        }
        return null;
    }

    private static NodeType findNode(ProcessType process, String uniqueName) {
        for (Object raw : process.getNode()) {
            NodeType node = (NodeType) raw;
            for (Object parameterRaw : node.getElementParameter()) {
                ElementParameterType parameter = (ElementParameterType) parameterRaw;
                if ("UNIQUE_NAME".equals(parameter.getName()) && uniqueName.equals(parameter.getValue())) {
                    return node;
                }
            }
        }
        return null;
    }

    private static ElementParameterType findElementParameter(NodeType node, String name) {
        for (Object raw : node.getElementParameter()) {
            ElementParameterType parameter = (ElementParameterType) raw;
            if (name.equals(parameter.getName())) {
                return parameter;
            }
        }
        return null;
    }

    private static Op parseOp(ProcessType process, Map<String, Object> raw) {
        Op op = new Op();
        op.kind = Json.str(raw.get("kind"));
        op.group = Json.str(raw.get("group"));
        op.node = Json.str(raw.get("node"));
        op.name = Json.str(raw.get("name"));
        op.type = Json.str(raw.get("type"));
        op.value = Json.str(raw.get("value"));
        if (op.kind == null) {
            throw new IllegalArgumentException("op kind is required");
        }
        if (op.name == null || op.name.isEmpty()) {
            throw new IllegalArgumentException("op name is required");
        }
        switch (op.kind) {
            case "ctx" -> {
                ContextType context = requireContext(process, op.group);
                ContextParameterType parameter = requireContextParameter(context, op.name);
                op.before = parameter.getValue();
            }
            case "ctxAdd" -> {
                ContextType context = requireContext(process, op.group);
                if (findContextParameter(context, op.name) != null) {
                    throw new IllegalArgumentException("context parameter already exists: " + context.getName() + "." + op.name);
                }
                if (op.type == null || op.type.isEmpty()) {
                    throw new IllegalArgumentException("ctxAdd needs a type, e.g. id_String");
                }
                op.before = null;
            }
            case "ctxRemove" -> {
                ContextType context = requireContext(process, op.group);
                ContextParameterType parameter = requireContextParameter(context, op.name);
                op.before = parameter.getValue();
            }
            case "param" -> {
                if ("UNIQUE_NAME".equals(op.name)) {
                    throw new IllegalArgumentException("use gui_edit_job_graph to rename a component safely");
                }
                if (!(raw.get("value") instanceof String)) {
                    throw new IllegalArgumentException("param requires an explicit string value");
                }
                NodeType node = requireNode(process, op.node);
                ElementParameterType parameter = requireElementParameter(node, op.name);
                op.before = parameter.getValue();
            }
            default -> throw new IllegalArgumentException("unknown op kind: " + op.kind);
        }
        return op;
    }

    private static ContextType requireContext(ProcessType process, String group) {
        ContextType context = findContext(process, group);
        if (context == null) {
            throw new IllegalArgumentException("context group not found: " + group);
        }
        return context;
    }

    private static ContextParameterType requireContextParameter(ContextType context, String name) {
        ContextParameterType parameter = findContextParameter(context, name);
        if (parameter == null) {
            throw new IllegalArgumentException("context parameter not found: " + context.getName() + "." + name);
        }
        return parameter;
    }

    private static NodeType requireNode(ProcessType process, String uniqueName) {
        NodeType node = findNode(process, uniqueName);
        if (node == null) {
            throw new IllegalArgumentException("node not found: " + uniqueName);
        }
        return node;
    }

    private static ElementParameterType requireElementParameter(NodeType node, String name) {
        ElementParameterType parameter = findElementParameter(node, name);
        if (parameter == null) {
            throw new IllegalArgumentException("parameter not found: " + name);
        }
        return parameter;
    }

    private static void mutate(ProcessType process, Op op) {
        switch (op.kind) {
            case "ctx" -> requireContextParameter(requireContext(process, op.group), op.name).setValue(op.value);
            case "ctxAdd" -> {
                ContextType context = requireContext(process, op.group);
                ContextParameterType parameter = TalendFileFactory.eINSTANCE.createContextParameterType();
                parameter.setName(op.name);
                parameter.setType(op.type);
                parameter.setValue(op.value == null ? "" : op.value);
                parameter.setRepositoryContextId("built-in");
                context.getContextParameter().add(parameter);
            }
            case "ctxRemove" -> requireContext(process, op.group).getContextParameter()
                .remove(requireContextParameter(requireContext(process, op.group), op.name));
            case "param" -> requireElementParameter(requireNode(process, op.node), op.name).setValue(op.value);
            default -> throw new IllegalArgumentException("unknown op kind: " + op.kind);
        }
    }

    private static void collectPalette(List<? extends PaletteEntry> entries, int depth,
                                       List<String> families, List<String> jobletEntries) {
        for (PaletteEntry entry : entries) {
            String label = entry.getLabel() == null ? "" : entry.getLabel();
            if (depth == 0) {
                families.add(label);
            }
            if (label.toLowerCase(Locale.ROOT).contains("joblet")) {
                jobletEntries.add((depth == 0 ? "[family] " : "entry ") + label);
            }
            if (entry instanceof PaletteContainer container && depth < 4) {
                collectPalette(container.getChildren(), depth + 1, families, jobletEntries);
            }
        }
    }

    private static String componentNameOf(PaletteEntry entry) {
        if (!(entry instanceof CreationToolEntry tool)) {
            return null;
        }
        Object factory = tool.getToolProperty(CreationTool.PROPERTY_CREATION_FACTORY);
        if (factory == null) {
            return null;
        }
        try {
            Object component = factory.getClass().getMethod("getComponent").invoke(factory);
            if (component == null) {
                return null;
            }
            return String.valueOf(component.getClass().getMethod("getName").invoke(component));
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void walkPalette(List<? extends PaletteEntry> entries, String path,
                                    List<String> families, boolean[] flags,
                                    String wantedFamily, String wantedComponent,
                                    List<String> matches) {
        for (PaletteEntry entry : entries) {
            if (!entry.isVisible()) {
                continue;
            }
            String label = entry.getLabel() == null ? "" : entry.getLabel();
            String here = path.isEmpty() ? label : path + "/" + label;
            if (path.isEmpty() && entry instanceof PaletteDrawer) {
                families.add(label);
                if (wantedFamily != null && wantedFamily.equals(label)) {
                    flags[0] = true;
                }
            }
            if (wantedComponent != null) {
                String name = componentNameOf(entry);
                if (name != null && (wantedComponent.equals(name) || wantedComponent.equals(label))) {
                    flags[1] = true;
                    matches.add(here);
                }
            }
            if (entry instanceof PaletteContainer container) {
                walkPalette(container.getChildren(), here, families, flags, wantedFamily, wantedComponent, matches);
            }
        }
    }


    private static PaletteEntry findPaletteEntry(List<? extends PaletteEntry> entries, String wanted) {
        for (PaletteEntry entry : entries) {
            String name = componentNameOf(entry);
            String label = entry.getLabel() == null ? "" : entry.getLabel();
            if ((name != null && wanted.equals(name)) || wanted.equals(label)) {
                return entry;
            }
            if (entry instanceof PaletteContainer container) {
                PaletteEntry found = findPaletteEntry(container.getChildren(), wanted);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static String palettePath(List<? extends PaletteEntry> entries, String path, String wanted) {
        for (PaletteEntry entry : entries) {
            String label = entry.getLabel() == null ? "" : entry.getLabel();
            String here = path.isEmpty() ? label : path + "/" + label;
            String name = componentNameOf(entry);
            if ((name != null && wanted.equals(name)) || wanted.equals(label)) {
                return here;
            }
            if (entry instanceof PaletteContainer container) {
                String found = palettePath(container.getChildren(), here, wanted);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static IComponent componentOf(PaletteEntry entry) {
        try {
            if (entry instanceof TalendCombinedTemplateCreationEntry combined) {
                return combined.getComponent();
            }
            if (entry instanceof CreationToolEntry tool) {
                Object factory = tool.getToolProperty(CreationTool.PROPERTY_CREATION_FACTORY);
                Object component = factory.getClass().getMethod("getComponent").invoke(factory);
                return component instanceof IComponent value ? value : null;
            }
        } catch (Exception ignored) {
            // Fall through to the caller's error.
        }
        return null;
    }

    /**
     * Read-only probe: opens the item, inserts one palette component through the
     * designer command, reports the resulting node, then undoes it and closes the
     * editor without saving. Used to prove whether a given nesting is supported.
     */
    private static String probeInsert(String arg) throws Exception {
        String[] parts = arg.split("\\s+");
        if (parts.length < 2) {
            return "{\"ok\":false,\"error\":\"probeInsert needs <item> <component> [x] [y]\"}";
        }
        String wanted = parts[0];
        String componentName = parts[1];
        int x = parts.length > 2 ? Integer.parseInt(parts[2]) : 250;
        int y = parts.length > 3 ? Integer.parseInt(parts[3]) : 250;
        return ui(() -> {
            IRepositoryViewObject object = findObject(wanted);
            IEditorPart opened = null;
            try {
                if (isOpen(object.getId())) {
                    return "{\"ok\":false,\"item\":" + quote(object.getLabel())
                        + ",\"error\":\"editor is already open; probe refuses to touch it\"}";
                }
                opened = openEditor(object);
                if (!(opened instanceof AbstractMultiPageTalendEditor multi)) {
                    return "{\"ok\":false,\"error\":\"not a Talend multi-page editor\"}";
                }
                AbstractTalendEditor design = multi.getTalendEditor();
                PaletteViewer viewer = design.getPaletteViewer2();
                if (viewer == null || viewer.getPaletteRoot() == null) {
                    return "{\"ok\":false,\"error\":\"palette not ready\"}";
                }
                PaletteEntry entry = findPaletteEntry(viewer.getPaletteRoot().getChildren(), componentName);
                if (entry == null) {
                    return "{\"ok\":false,\"item\":" + quote(object.getLabel())
                        + ",\"error\":\"component not offered: " + componentName + "\"}";
                }
                String path = palettePath(viewer.getPaletteRoot().getChildren(), "", componentName);
                IComponent component = componentOf(entry);
                if (component == null) {
                    return "{\"ok\":false,\"error\":\"palette entry carries no component\"}";
                }
                IProcess2 process = design.getProcess();
                if (!(process instanceof Process designerProcess)) {
                    return "{\"ok\":false,\"error\":\"process is not a designer Process\"}";
                }
                int before = designerProcess.getGraphicalNodes().size();
                Node node = new Node(component, process);
                NodeContainer container;
                if (process.getClass().getName().startsWith("org.talend.designer.sparkjoblet.")) {
                    Class<?> containerClass = process.getClass().getClassLoader()
                        .loadClass("org.talend.designer.sparkjoblet.container.SparkJobletContainer");
                    container = (NodeContainer) containerClass.getConstructor(Node.class).newInstance(node);
                } else {
                    container = new NodeContainer(node);
                }
                CreateNodeContainerCommand command =
                    new CreateNodeContainerCommand(designerProcess, container, new Point(x, y));
                boolean canExecute = command.canExecute();
                String inserted = null;
                if (canExecute) {
                    command.execute();
                    inserted = node.getUniqueName();
                }
                int after = designerProcess.getGraphicalNodes().size();
                boolean undone = false;
                if (canExecute) {
                    command.undo();
                    undone = designerProcess.getGraphicalNodes().size() == before;
                }
                return "{\"ok\":true,\"item\":" + quote(object.getLabel())
                    + ",\"component\":" + quote(componentName)
                    + ",\"palettePath\":" + quote(path)
                    + ",\"canExecute\":" + canExecute
                    + ",\"nodesBefore\":" + before
                    + ",\"nodesAfter\":" + after
                    + ",\"inserted\":" + quote(inserted)
                    + ",\"undone\":" + undone
                    + ",\"unsaved\":" + opened.isDirty() + "}";
            } catch (Throwable problem) {
                return "{\"ok\":false,\"item\":" + quote(object.getLabel())
                    + ",\"error\":" + quote(String.valueOf(problem)) + "}";
            } finally {
                if (opened != null) {
                    try {
                        opened.getSite().getPage().closeEditor(opened, false);
                    } catch (Exception ignored) {
                        // Closing is best effort; nothing was saved.
                    }
                }
            }
        });
    }


    private static String palette(String arg) throws Exception {
        Map<String, Object> query = arg != null && arg.startsWith("{")
            ? Json.map(Json.parse(arg))
            : Collections.emptyMap();
        String wantedFamily = Json.str(query.get("family"));
        String wantedComponent = Json.str(query.get("component"));
        return ui(() -> {
            IWorkbenchPage page = PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage();
            if (page == null) {
                return "{\"ok\":false,\"code\":\"NO_WORKBENCH_PAGE\",\"error\":\"no active workbench page\"}";
            }
            IEditorPart active = page.getActiveEditor();
            if (active == null) {
                return "{\"ok\":false,\"code\":\"NO_ACTIVE_EDITOR\",\"error\":\"no active editor\"}";
            }
            if (!(active instanceof AbstractMultiPageTalendEditor multi)) {
                return "{\"ok\":false,\"code\":\"UNSUPPORTED_EDITOR\",\"editor\":" + quote(active.getTitle()) + "}";
            }
            AbstractTalendEditor design = multi.getTalendEditor();
            if (design == null) {
                return "{\"ok\":false,\"code\":\"PALETTE_NOT_READY\",\"error\":\"no designer page\"}";
            }
            PaletteViewer viewer = design.getPaletteViewer2();
            if (viewer == null || viewer.getPaletteRoot() == null) {
                return "{\"ok\":false,\"code\":\"PALETTE_NOT_READY\",\"error\":\"no palette viewer\"}";
            }
            List<String> families = new ArrayList<>();
            List<String> matches = new ArrayList<>();
            boolean[] flags = new boolean[2];
            walkPalette(viewer.getPaletteRoot().getChildren(), "", families, flags,
                wantedFamily, wantedComponent, matches);
            List<String> quotedFamilies = new ArrayList<>();
            for (String family : families) {
                quotedFamilies.add(quote(family));
            }
            List<String> quotedMatches = new ArrayList<>();
            for (String match : matches) {
                quotedMatches.add(quote(match));
            }
            String itemId = null;
            String version = null;
            if (active.getEditorInput() instanceof IRepositoryEditorInput repositoryInput) {
                itemId = repositoryInput.getId();
                version = repositoryInput.getVersion();
            }
            return "{\"ok\":true,\"editor\":" + quote(active.getTitle())
                + ",\"itemId\":" + quote(itemId)
                + ",\"version\":" + quote(version)
                + ",\"dirty\":" + active.isDirty()
                + ",\"families\":[" + String.join(",", quotedFamilies) + "]"
                + ",\"familyOffered\":" + (wantedFamily == null ? "null" : Boolean.toString(flags[0]))
                + ",\"componentOffered\":" + (wantedComponent == null ? "null" : Boolean.toString(flags[1]))
                + ",\"matches\":[" + String.join(",", matches.isEmpty() ? new ArrayList<>() : quotedMatches) + "]}";
        });
    }

    private static String close(String wanted) throws Exception {
        if (wanted.isEmpty()) {
            return "{\"ok\":false,\"error\":\"close needs an item label or id\"}";
        }
        return ui(() -> {
            IRepositoryViewObject object = findObject(wanted);
            String id = object.getId();
            boolean force = wanted.contains(" force");
            int closed = 0;
            int failed = 0;
            List<String> dirty = new ArrayList<>();
            for (IWorkbenchWindow window : PlatformUI.getWorkbench().getWorkbenchWindows()) {
                for (IWorkbenchPage page : window.getPages()) {
                    for (IEditorReference reference : page.getEditorReferences()) {
                        try {
                            IEditorInput input = reference.getEditorInput();
                            if (input instanceof IRepositoryEditorInput repositoryInput
                                && id.equals(repositoryInput.getId())) {
                                try {
                                    if (reference.isDirty()) {
                                        dirty.add(reference.getName());
                                        if (!force) {
                                            continue;
                                        }
                                    }
                                    if (page.closeEditor(reference.getEditor(false), false)) {
                                        closed++;
                                    } else {
                                        failed++;
                                    }
                                } catch (Exception closeProblem) {
                                    failed++;
                                }
                            }
                        } catch (Exception ignored) {
                            // Closing a broken editor is not worth failing the call.
                        }
                    }
                }
            }
            if (!dirty.isEmpty() && !force) {
                return "{\"ok\":false,\"id\":" + quote(id)
                    + ",\"error\":" + quote("editor has unsaved changes: " + String.join(", ", dirty)
                        + "; pass force=true to close without saving")
                    + ",\"closed\":" + closed + "}";
            }
            if (failed > 0) {
                return "{\"ok\":false,\"id\":" + quote(id) + ",\"label\":" + quote(object.getLabel())
                    + ",\"error\":" + quote("the editor could not be closed; it is still open")
                    + ",\"closed\":" + closed + ",\"failed\":" + failed + "}";
            }
            return "{\"ok\":true,\"id\":" + quote(id) + ",\"label\":" + quote(object.getLabel())
                + ",\"closed\":" + closed
                + ",\"dirty\":[" + String.join(",", dirty.stream().map(McpActivator::quote).toList()) + "]}";
        });
    }

    static File fileOf(Resource resource) {
        if (resource == null || resource.getURI() == null) {
            return null;
        }
        URI uri = resource.getURI();
        if (uri.isPlatformResource()) {
            IFile file = ResourcesPlugin.getWorkspace().getRoot().getFile(new org.eclipse.core.runtime.Path(uri.toPlatformString(true)));
            IPath location = file.getLocation();
            return location == null ? null : location.toFile();
        }
        if ("file".equals(uri.scheme())) {
            String path = uri.toFileString();
            if (path == null) {
                return null;
            }
            File file = new File(path);
            return file.isAbsolute() ? file : null;
        }
        return null;
    }

    static Map<String, byte[]> snapshotItem(Item item) {
        Map<String, byte[]> files = new LinkedHashMap<>();
        for (Resource resource : new Resource[] { designResource(item), item == null ? null : item.eResource() }) {
            File file = fileOf(resource);
            if (file == null || !file.isFile()) {
                return null;
            }
            try {
                if (Files.isSymbolicLink(file.toPath())) {
                    return null;
                }
                files.put(file.getCanonicalPath(), Files.readAllBytes(file.toPath()));
            } catch (Exception problem) {
                return null;
            }
        }
        if (files.size() != 2) {
            return null;
        }
        java.util.Iterator<String> paths = files.keySet().iterator();
        try {
            return Files.isSameFile(new File(paths.next()).toPath(), new File(paths.next()).toPath())
                ? null : files;
        } catch (Exception problem) {
            return null;
        }
    }

    private static boolean restoreFiles(Map<String, byte[]> files) {
        boolean ok = true;
        for (Map.Entry<String, byte[]> entry : files.entrySet()) {
            File target = new File(entry.getKey());
            File temporary = new File(target.getParentFile(), target.getName() + ".restore-" + System.nanoTime());
            try {
                Files.write(temporary.toPath(), entry.getValue());
                try {
                    Files.move(temporary.toPath(), target.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException fallback) {
                    File backup = new File(target.getParentFile(),
                        target.getName() + ".bak-" + System.nanoTime());
                    boolean copied = false;
                    boolean restoredBackup = false;
                    boolean replaced = false;
                    try {
                        if (target.isFile()) {
                            Files.copy(target.toPath(), backup.toPath(),
                                java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
                            copied = true;
                        }
                        Files.move(temporary.toPath(), target.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        replaced = true;
                    } catch (Throwable moveFailure) {
                        if (copied) {
                            try {
                                Files.copy(backup.toPath(), target.toPath(),
                                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                                restoredBackup = true;
                            } catch (Throwable ignored) {
                                // Keep the backup: the target state is unknown.
                            }
                        }
                        throw moveFailure;
                    } finally {
                        if (copied && (replaced || restoredBackup)) {
                            backup.delete();
                        }
                    }
                }
            } catch (Throwable problem) {
                ok = false;
                try {
                    File snapshot = new File(target.getParentFile(),
                        target.getName() + ".snapshot-" + System.nanoTime());
                    Files.write(snapshot.toPath(), entry.getValue());
                    if (Files.size(snapshot.toPath()) == entry.getValue().length) {
                        Files.deleteIfExists(temporary.toPath());
                    }
                } catch (Exception ignored) {
                    // A complete copy is not proven; leave the temp file alone.
                }
            }
        }
        return ok;
    }

    private static boolean reloadModel(Item item) {
        return reloadModel(item, false);
    }

    private static boolean reloadModel(Item item, boolean checkErrors) {
        boolean ok = true;
        Resource design;
        Resource properties;
        try {
            design = designResource(item);
            properties = item == null ? null : item.eResource();
        } catch (Throwable problem) {
            return false;
        }
        for (Resource resource : new Resource[] { design, properties }) {
            if (resource == null) {
                ok = false;
                continue;
            }
            try {
                resource.unload();
                resource.load(Collections.emptyMap());
                if (checkErrors && !resource.getErrors().isEmpty()) {
                    ok = false;
                }
            } catch (Throwable problem) {
                ok = false;
            }
        }
        return ok;
    }


    private static String[] textLines(String value) {
        if (value == null || value.isEmpty()) {
            return new String[0];
        }
        return value.split("\n", -1);
    }

    private static boolean inRanges(int line, List<String> ranges) {
        for (String range : ranges) {
            String[] pair = range.split("-");
            if (pair.length != 2) {
                continue;
            }
            try {
                int from = Integer.parseInt(pair[0].trim());
                int to = Integer.parseInt(pair[1].trim());
                if (line >= from && line <= to) {
                    return true;
                }
            } catch (NumberFormatException ignored) {
                // Ignore malformed ranges; the plan validation already rejected them.
            }
        }
        return false;
    }

    static ElementParameterType param(String name, String field, String value) {
        ElementParameterType parameter = TalendFileFactory.eINSTANCE.createElementParameterType();
        parameter.setName(name);
        parameter.setField(field);
        parameter.setValue(value);
        return parameter;
    }

    private static String uniqueName(NodeType node) {
        for (Object raw : node.getElementParameter()) {
            ElementParameterType parameter = (ElementParameterType) raw;
            if ("UNIQUE_NAME".equals(parameter.getName())) {
                return parameter.getValue();
            }
        }
        return null;
    }


    private static String setProcessParam(String payload) throws Exception {
        Map<String, Object> plan = Json.map(Json.parse(payload));
        String itemRef = Json.str(plan.get("item"));
        String name = Json.str(plan.get("name"));
        String value = Json.str(plan.get("value"));
        String expectedRevision = Json.str(plan.get("expectedRevision"));
        if (itemRef == null || name == null || value == null) {
            return "{\"ok\":false,\"error\":\"setProcessParam needs item, name, value\"}";
        }
        if (!Boolean.TRUE.equals(plan.get("confirm"))) {
            return "{\"ok\":false,\"error\":\"write refused: pass confirm=true explicitly\"}";
        }
        synchronized (WRITE_LOCK) {
            return ui(() -> {
                IRepositoryViewObject object = findObject(itemRef);
                Item item = object.getProperty().getItem();
                if (expectedRevision != null && !expectedRevision.isEmpty()
                    && !expectedRevision.equals(modelRevision(item))) {
                    throw new IllegalStateException("revision changed since the plan");
                }
                if (isOpen(object.getId())) {
                    throw new IllegalStateException("editor is open: close it first");
                }
                org.talend.designer.core.model.utils.emf.talendfile.ProcessType process =
                    item instanceof org.talend.core.model.properties.JobletProcessItem joblet
                        ? joblet.getJobletProcess()
                        : item instanceof ProcessItem processItem ? processItem.getProcess() : null;
                if (process == null) {
                    return "{\"ok\":false,\"error\":\"unsupported item type: "
                        + item.getClass().getSimpleName() + "\"}";
                }
                String before = null;
                org.talend.designer.core.model.utils.emf.talendfile.ParametersType parameters =
                    process.getParameters();
                if (parameters == null) {
                    return "{\"ok\":false,\"error\":\"process has no parameter container\"}";
                }
                for (Object rawParameter : parameters.getElementParameter()) {
                    ElementParameterType parameter = (ElementParameterType) rawParameter;
                    if (!name.equals(parameter.getName())) {
                        continue;
                    }
                    before = parameter.getValue();
                    parameter.setValue(value);
                    ProxyRepositoryFactory.getInstance().save(item, true);
                    return "{\"ok\":true,\"item\":" + quote(object.getLabel())
                        + ",\"name\":" + quote(name)
                        + ",\"before\":" + quote(before)
                        + ",\"after\":" + quote(value)
                        + ",\"revision\":" + quote(modelRevision(item)) + "}";
                }
                return "{\"ok\":false,\"error\":\"process parameter not found: " + name + "\"}";
            });
        }
    }

    private static String extractSource(String payload) throws Exception {
        Map<String, Object> plan = Json.map(Json.parse(payload));
        List<Object> incomingFragments = plan.get("fragments") instanceof List
            ? Json.list(plan.get("fragments")) : Collections.emptyList();
        if (Boolean.TRUE.equals(plan.get("sparkNative")) && incomingFragments.size() == 2
            && (Json.str(plan.get("physicalPort")) == null || Json.str(plan.get("physicalPort")).isEmpty())) {
            String targetId = Json.str(plan.get("jobletId"));
            if (targetId != null && !targetId.isEmpty()) {
                Item target = findObjectById(targetId).getProperty().getItem();
                if (target instanceof org.talend.designer.sparkjoblet.model.sparkJobletProperties.SparkJobletProcessItem) {
                    throw new IllegalStateException("spark cut requires the physical output port");
                }
            }
        }
        String source = Json.str(plan.get("source"));
        String joblet = Json.str(plan.get("joblet"));
        List<Object> ids = Json.list(plan.get("nodes"));
        if (source == null || joblet == null || ids == null || ids.isEmpty()) {
            return "{\"ok\":false,\"error\":\"extractSource needs source, joblet and nodes\"}";
        }
        if (!Boolean.TRUE.equals(plan.get("confirm"))) {
            return "{\"ok\":false,\"error\":\"write refused: pass confirm=true explicitly\"}";
        }
        Set<String> selected = new LinkedHashSet<>();
        for (Object id : ids) {
            selected.add(String.valueOf(id));
        }
        Map<String, Object> boundary = plan.get("boundary") instanceof Map ? Json.map(plan.get("boundary")) : Collections.emptyMap();
        Map<String, Object> portNames = plan.get("portNames") instanceof Map ? Json.map(plan.get("portNames")) : Collections.emptyMap();
        String inputPort = Json.str(portNames.get("input"));
        String outputPort = Json.str(portNames.get("output"));
        if (inputPort == null || inputPort.isEmpty()) {
            inputPort = "INPUT_1";
        }
        if (outputPort == null || outputPort.isEmpty()) {
            outputPort = "OUTPUT_1";
        }
        final String requestedInput = inputPort;
        final String requestedOutput = outputPort;
        String expectedRevision = Json.str(plan.get("expectedRevision"));
        String jobletRevision = Json.str(plan.get("jobletRevision"));
        String fillReceipt = Json.str(plan.get("fillReceipt"));
        String jobletId = Json.str(plan.get("jobletId"));
        String sourceId = Json.str(plan.get("sourceId"));
        List<Object> fragments = plan.get("fragments") instanceof List ? Json.list(plan.get("fragments")) : Collections.emptyList();
        java.util.LinkedHashMap<String, String> keptCodes = new java.util.LinkedHashMap<>();
        java.util.LinkedHashMap<String, String> keptParameters = new java.util.LinkedHashMap<>();
        java.util.LinkedHashSet<String> keptNodeNames = new java.util.LinkedHashSet<>();
        for (Object rawFragment : fragments) {
            Map<String, Object> fragment = Json.map(rawFragment);
            String node = Json.str(fragment.get("node"));
            String code = Json.str(fragment.get("sourceCode"));
            String parameter = Json.str(fragment.get("parameter"));
            if (node == null || code == null) {
                return "{\"ok\":false,\"error\":\"fragment needs node, sourceCode and parameter\"}";
            }
            if (!selected.contains(node)) {
                return "{\"ok\":false,\"error\":\"fragment node is not in the selection: " + node + "\"}";
            }
            keptCodes.put(node, code);
            keptNodeNames.add(node);
            if (parameter != null) {
                keptParameters.put(node, parameter);
            }
        }
        if (jobletRevision == null || jobletRevision.isEmpty()) {
            throw new IllegalStateException("jobletRevision is required: pass the revision returned by fillJoblet");
        }
        if (jobletId == null || jobletId.isEmpty()) {
            throw new IllegalStateException("jobletId is required: pass the id returned by createJoblet");
        }
        final java.util.Map<String, String> keptCodeMap = keptCodes;
        final java.util.Map<String, String> keptParameterMap = keptParameters;
        final java.util.Set<String> keptNodeSet = keptNodeNames;
        synchronized (WRITE_LOCK) {
        return ui(() -> {
            IRepositoryViewObject object = sourceId == null || sourceId.isEmpty()
                ? findObject(source)
                : findObjectById(sourceId);
            if (isOpen(object.getId())) {
                throw new IllegalStateException("source editor is open: close it first");
            }
            Item item = object.getProperty().getItem();
            if (expectedRevision == null || expectedRevision.isEmpty()) {
                throw new IllegalStateException("expectedRevision is required");
            }
            if (!expectedRevision.equals(modelRevision(item))) {
                throw new IllegalStateException("source revision changed since the plan was built");
            }
            ProcessType process = item instanceof JobletProcessItem jobletItem
                ? jobletItem.getJobletProcess()
                : ((ProcessItem) item).getProcess();

            IRepositoryViewObject jobletObject = findObjectById(jobletId);
            if (jobletObject.getId().equals(object.getId())) {
                throw new IllegalStateException("target joblet is the source item itself");
            }
            Item jobletItem2 = jobletObject.getProperty().getItem();
            if (!(jobletItem2 instanceof org.talend.core.model.properties.JobletProcessItem copiedJoblet)) {
                throw new IllegalStateException("joblet target is not a joblet: " + joblet);
            }
            if (!jobletRevision.equals(modelRevision(jobletItem2))) {
                throw new IllegalStateException("target joblet changed since fillJoblet");
            }
            if (fillReceipt == null || fillReceipt.isEmpty()) {
                throw new IllegalStateException("fillReceipt is required: pass the receipt returned by fillJoblet");
            }
            java.util.TreeSet<String> fragmentSignature = new java.util.TreeSet<>();
            for (Object rawFragment : fragments) {
                Map<String, Object> fragment = Json.map(rawFragment);
                fragmentSignature.add(Json.str(fragment.get("node")) + ":"
                    + Json.str(fragment.get("parameter")) + ":"
                    + sha256Hex(Json.str(fragment.get("jobletCode"))) + ":"
                    + sha256Hex(Json.str(fragment.get("sourceCode"))));
            }
            String expectedReceipt = sha256Hex(String.join("|", String.valueOf(object.getId()),
                expectedRevision, String.valueOf(jobletObject.getId()), jobletRevision,
                String.join(",", new java.util.TreeSet<>(selected)), String.join(",", fragmentSignature)));
            String issued = FILL_RECEIPTS.remove(fillReceipt);
            if (issued == null || !issued.equals(String.join("|", String.valueOf(object.getId()),
                expectedRevision, String.valueOf(jobletObject.getId()), jobletRevision,
                String.join(",", new java.util.TreeSet<>(selected)), String.join(",", fragmentSignature)))) {
                throw new IllegalStateException("fillReceipt was not issued by fillJoblet for this source, selection and joblet");
            }
            if (!fillReceipt.equals(expectedReceipt)) {
                throw new IllegalStateException("fillReceipt does not match this source, selection and joblet");
            }
            boolean sourceSpark = item.getClass().getName().contains("SparkJoblet")
                || "Spark".equalsIgnoreCase(process.getFramework());
            boolean targetSpark = jobletItem2.getClass().getName().contains("SparkJoblet");
            if (sourceSpark != targetSpark) {
                throw new IllegalStateException("source is " + (sourceSpark ? "Spark" : "Standard")
                    + " but the joblet is " + (targetSpark ? "Spark" : "Standard"));
            }
            String savedInput = null;
            String savedOutput = null;
            for (Object rawPort : copiedJoblet.getJobletProcess().getJobletNodes()) {
                org.talend.designer.joblet.model.JobletNode portNode =
                    (org.talend.designer.joblet.model.JobletNode) rawPort;
                String portName = null;
                for (Object rawParam : portNode.getElementParameter()) {
                    ElementParameterType parameter = (ElementParameterType) rawParam;
                    if ("UNIQUE_NAME".equals(parameter.getName())) {
                        portName = parameter.getValue();
                        break;
                    }
                }
                if (portName == null) {
                    continue;
                }
                if ("INPUT".equals(portNode.getComponentName())) {
                    savedInput = portName;
                } else if ("OUTPUT".equals(portNode.getComponentName())) {
                    savedOutput = portName;
                }
            }
            if (savedInput == null || savedOutput == null) {
                throw new IllegalStateException("target joblet has no INPUT/OUTPUT port");
            }
            if (!savedInput.equals(requestedInput) || !savedOutput.equals(requestedOutput)) {
                throw new IllegalStateException("requested port names " + requestedInput + "/" + requestedOutput
                    + " do not match the target joblet " + savedInput + "/" + savedOutput);
            }
            final String inputName = savedInput;
            final String outputName = savedOutput;
            Set<String> copiedNames = new LinkedHashSet<>();
            for (Object rawNode : copiedJoblet.getJobletProcess().getNode()) {
                copiedNames.add(uniqueName((NodeType) rawNode));
            }
            for (String wanted : selected) {
                if (!copiedNames.contains(wanted)) {
                    throw new IllegalStateException("target joblet does not contain " + wanted
                        + "; refusing to delete the source nodes");
                }
            }

            List<Map<String, Object>> inputEdges = new ArrayList<>();
            for (Object raw : edgeList(boundary, "inputs")) {
                Map<String, Object> edge = Json.map(raw);
                if (Json.str(edge.get("from")) == null || Json.str(edge.get("to")) == null) {
                    throw new IllegalStateException("boundary input needs from and to");
                }
                String connector = Json.str(edge.get("connector"));
                if (connector != null && !connector.isEmpty() && !"FLOW".equals(connector)
                    && !connector.startsWith("OUTPUT")) {
                    throw new IllegalStateException("input boundary connector is not FLOW: " + connector);
                }
                inputEdges.add(edge);
            }
            List<Map<String, Object>> outputEdges = new ArrayList<>();
            for (Object raw : edgeList(boundary, "outputs")) {
                Map<String, Object> edge = Json.map(raw);
                if (Json.str(edge.get("from")) == null || Json.str(edge.get("to")) == null) {
                    throw new IllegalStateException("boundary output needs from and to");
                }
                String connector = Json.str(edge.get("connector"));
                if (connector != null && !connector.isEmpty() && !"FLOW".equals(connector)
                    && !connector.startsWith("OUTPUT")) {
                    throw new IllegalStateException("output boundary connector is not FLOW: " + connector);
                }
                outputEdges.add(edge);
            }
            if (outputEdges.size() > 1) {
                throw new IllegalStateException("more than one output boundary edge; one OUTPUT port cannot carry them");
            }
            Set<String> inputStreams = new LinkedHashSet<>();
            for (Map<String, Object> edge : inputEdges) {
                inputStreams.add(Json.str(edge.get("from")) + "|" + Json.str(edge.get("label")));
            }
            if (inputStreams.size() > 1) {
                throw new IllegalStateException("several input streams (" + inputStreams
                    + "); one INPUT port cannot tell them apart");
            }
            String keptEdgeSource = null;
            String keptEdgeTarget = null;
            Object keptEdge = null;
            if (!keptNodeSet.isEmpty()) {
                for (Object raw : process.getConnection()) {
                    org.talend.designer.core.model.utils.emf.talendfile.ConnectionType connection =
                        (org.talend.designer.core.model.utils.emf.talendfile.ConnectionType) raw;
                    if (keptNodeSet.contains(connection.getSource())
                        && keptNodeSet.contains(connection.getTarget())) {
                        if (keptEdge != null) {
                            throw new IllegalStateException(
                                "fragments are not on one line: more than one kept-to-kept edge");
                        }
                        keptEdge = raw;
                        keptEdgeSource = connection.getSource();
                        keptEdgeTarget = connection.getTarget();
                    }
                }
            }
            if (keptNodeSet.size() > 2) {
                throw new IllegalStateException("at most two kept fragments are supported");
            }
            if (keptNodeSet.size() > 1 && keptEdge == null) {
                throw new IllegalStateException(
                    "multi-fragment extraction needs a direct edge between the kept nodes");
            }
            if (keptNodeSet.size() == 2) {
                org.talend.designer.core.model.utils.emf.talendfile.ConnectionType cut =
                    (org.talend.designer.core.model.utils.emf.talendfile.ConnectionType) keptEdge;
                if (!"FLOW".equals(cut.getConnectorName())) {
                    throw new IllegalStateException("the kept-to-kept edge must be FLOW, not "
                        + cut.getConnectorName());
                }
                for (Object rawBoundary : edgeList(boundary, "inputs")) {
                    Map<String, Object> edge = Json.map(rawBoundary);
                    if (!keptEdgeSource.equals(Json.str(edge.get("to")))) {
                        throw new IllegalStateException("the joblet input must feed the first kept fragment "
                            + keptEdgeSource + ", not " + Json.str(edge.get("to")));
                    }
                }
                for (Object rawBoundary : edgeList(boundary, "outputs")) {
                    Map<String, Object> edge = Json.map(rawBoundary);
                    if (!keptEdgeTarget.equals(Json.str(edge.get("from")))) {
                        throw new IllegalStateException("the joblet output must leave from the second kept fragment "
                            + keptEdgeTarget + ", not " + Json.str(edge.get("from")));
                    }
                }
            }
            List<Object> staleConnections = new ArrayList<>();
            for (Object raw : process.getConnection()) {
                org.talend.designer.core.model.utils.emf.talendfile.ConnectionType connection =
                    (org.talend.designer.core.model.utils.emf.talendfile.ConnectionType) raw;
                String sourceName = connection.getSource();
                String targetName = connection.getTarget();
                boolean sourceKept = keptNodeSet.contains(sourceName);
                boolean targetKept = keptNodeSet.contains(targetName);
                boolean sourceRemoved = selected.contains(sourceName) && !sourceKept;
                boolean targetRemoved = selected.contains(targetName) && !targetKept;
                boolean singleKeptOutput = keptEdge == null && sourceKept && !selected.contains(targetName);
                if (raw == keptEdge || sourceRemoved || targetRemoved
                    || (sourceKept && targetKept) || singleKeptOutput) {
                    staleConnections.add(raw);
                }
            }
            Set<Map<String, Object>> consumedInputs = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            Set<Map<String, Object>> consumedOutputs = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            for (Object raw : staleConnections) {
                org.talend.designer.core.model.utils.emf.talendfile.ConnectionType connection =
                    (org.talend.designer.core.model.utils.emf.talendfile.ConnectionType) raw;
                boolean fromInside = selected.contains(connection.getSource());
                boolean toInside = selected.contains(connection.getTarget());
                if (fromInside && toInside) {
                    continue;
                }
                List<Map<String, Object>> pool = toInside ? inputEdges : outputEdges;
                Set<Map<String, Object>> consumed = toInside ? consumedInputs : consumedOutputs;
                Map<String, Object> match = null;
                for (Map<String, Object> edge : pool) {
                    if (consumed.contains(edge)) {
                        continue;
                    }
                    if (!String.valueOf(edge.get("from")).equals(connection.getSource())
                        || !String.valueOf(edge.get("to")).equals(connection.getTarget())) {
                        continue;
                    }
                    String connector = Json.str(edge.get("connector"));
                    if (connector != null && !connector.isEmpty()
                        && !connector.equals(connection.getConnectorName())) {
                        continue;
                    }
                    String label = Json.str(edge.get("label"));
                    if (label != null && !label.isEmpty() && !label.equals(connection.getLabel())) {
                        continue;
                    }
                    match = edge;
                    break;
                }
                if (match == null) {
                    throw new IllegalStateException("boundary is incomplete: connection "
                        + connection.getSource() + " -> " + connection.getTarget()
                        + " (" + connection.getConnectorName() + ", " + connection.getLabel()
                        + ") would be deleted without a replacement");
                }
                consumed.add(match);
            }
            int requiredInputs = inputEdges.size();
            if (!keptNodeSet.isEmpty()) {
                for (Map<String, Object> edge : inputEdges) {
                    if (keptNodeSet.contains(String.valueOf(edge.get("to")))) {
                        requiredInputs--;
                    }
                }
            }
            int requiredOutputs = outputEdges.size();
            if (keptEdge != null) {
                for (Map<String, Object> edge : outputEdges) {
                    if (keptNodeSet.contains(String.valueOf(edge.get("from")))) {
                        requiredOutputs--;
                    }
                }
            }
            if (consumedInputs.size() != requiredInputs || consumedOutputs.size() != requiredOutputs) {
                throw new IllegalStateException("boundary lists edges that do not exist between the selection and the rest");
            }
            int incomingCount = 0;
            if (!keptNodeSet.isEmpty()) {
                for (Map<String, Object> edge : inputEdges) {
                    String to = String.valueOf(edge.get("to"));
                    if (!keptNodeSet.contains(to)) {
                        return "{\"ok\":false,\"error\":\"with a fragment the joblet input must come from the kept node; "
                            + to + " is extracted whole\"}";
                    }
                }
                for (Object raw : process.getConnection()) {
                    org.talend.designer.core.model.utils.emf.talendfile.ConnectionType connection =
                        (org.talend.designer.core.model.utils.emf.talendfile.ConnectionType) raw;
                    if (keptNodeSet.contains(connection.getTarget())
                        && selected.contains(connection.getSource())
                        && !keptNodeSet.contains(connection.getSource())) {
                        return "{\"ok\":false,\"error\":\"the kept fragment node is fed by " + connection.getSource()
                            + ", which is extracted whole; keep that producer or move the fragment\"}";
                    }
                }
            }
            Set<String> realStreams = new LinkedHashSet<>();
            for (Object raw : staleConnections) {
                org.talend.designer.core.model.utils.emf.talendfile.ConnectionType connection =
                    (org.talend.designer.core.model.utils.emf.talendfile.ConnectionType) raw;
                if (selected.contains(connection.getTarget()) && !selected.contains(connection.getSource())) {
                    incomingCount++;
                    realStreams.add(connection.getSource() + "|" + connection.getLabel());
                }
            }
            if (incomingCount > 1) {
                throw new IllegalStateException("more than one incoming boundary edge (" + incomingCount
                    + "); one INPUT port cannot carry them");
            }

            Map<String, List<String>> externalAdjacency = new LinkedHashMap<>();
            for (Object raw : process.getConnection()) {
                org.talend.designer.core.model.utils.emf.talendfile.ConnectionType connection =
                    (org.talend.designer.core.model.utils.emf.talendfile.ConnectionType) raw;
                if (staleConnections.contains(raw)) {
                    continue;
                }
                externalAdjacency.computeIfAbsent(connection.getSource(), key -> new ArrayList<>())
                    .add(connection.getTarget());
            }
            for (Object raw : process.getNode()) {
                NodeType node = (NodeType) raw;
                String unique = uniqueName(node);
                if (unique == null || selected.contains(unique)) {
                    continue;
                }
                for (Object rawParam : node.getElementParameter()) {
                    ElementParameterType parameter = (ElementParameterType) rawParam;
                    if ("OUTPUT_CACHE".equals(parameter.getName()) && parameter.getValue() != null
                        && !selected.contains(parameter.getValue())) {
                        externalAdjacency.computeIfAbsent(parameter.getValue(), key -> new ArrayList<>())
                            .add(unique);
                    }
                }
            }
            for (Map<String, Object> output : outputEdges) {
                for (Map<String, Object> input : inputEdges) {
                    String from = String.valueOf(output.get("to"));
                    String goal = String.valueOf(input.get("from"));
                    Set<String> seen = new java.util.HashSet<>();
                    java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
                    queue.add(from);
                    seen.add(from);
                    boolean cycle = false;
                    while (!queue.isEmpty()) {
                        String current = queue.poll();
                        if (current.equals(goal)) {
                            cycle = true;
                            break;
                        }
                        for (String next : externalAdjacency.getOrDefault(current, Collections.emptyList())) {
                            if (seen.add(next)) {
                                queue.add(next);
                            }
                        }
                    }
                    if (cycle) {
                        throw new IllegalStateException("extraction would create a cycle through the new joblet: "
                            + from + " reaches " + goal);
                    }
                }
            }

            String jobletComponent = jobletObject.getLabel();
            if (jobletComponent == null || jobletComponent.isEmpty()) {
                throw new IllegalStateException("target joblet has no label");
            }
            String templateName = Json.str(plan.get("template"));
            NodeType template = null;
            for (Object raw : process.getNode()) {
                NodeType node = (NodeType) raw;
                String componentName = node.getComponentName();
                if (componentName == null) {
                    continue;
                }
                if (templateName != null ? templateName.equals(componentName) : componentName.startsWith("JL_")) {
                    template = node;
                    break;
                }
            }
            if (template == null && templateName != null && !templateName.isEmpty()) {
                throw new IllegalStateException("template " + templateName
                    + " was not found in the edited process");
            }
            NodeType instance;
            if (template == null) {
                instance = TalendFileFactory.eINSTANCE.createNodeType();
                instance.setComponentName(jobletComponent);
                instance.setComponentVersion(jobletObject.getVersion());
            } else {
                instance = (NodeType) EcoreUtil.copy(template);
            }
            instance.setComponentName(jobletComponent);
            setParameter(instance, "LABEL", jobletComponent);
            String instanceName = jobletComponent + "_1";
            for (int suffix = 2; uniqueTaken(process, instanceName); suffix++) {
                instanceName = jobletComponent + "_" + suffix;
            }
            setParameter(instance, "UNIQUE_NAME", instanceName);
            setCheck(instance, "ACTIVATE", "true");
            boolean sparkJoblet = jobletItem2 instanceof
                org.talend.designer.sparkjoblet.model.sparkJobletProperties.SparkJobletProcessItem;
            setParameter(instance, "FAMILY", sparkJoblet ? "Spark Joblets" : "Joblets");
            setParamTyped(instance, "PROCESS_TYPE_VERSION", "CLOSED_LIST", "Latest");

            List<Object> inputColumns = new ArrayList<>();
            List<Object> outputColumns = new ArrayList<>();
            for (Object rawPort : copiedJoblet.getJobletProcess().getJobletNodes()) {
                org.talend.designer.joblet.model.JobletNode portNode =
                    (org.talend.designer.joblet.model.JobletNode) rawPort;
                boolean input = "INPUT".equals(portNode.getComponentName());
                boolean output = "OUTPUT".equals(portNode.getComponentName());
                if (!input && !output) {
                    continue;
                }
                for (Object rawMetadata : portNode.getMetadata()) {
                    org.talend.designer.core.model.utils.emf.talendfile.MetadataType metadata =
                        (org.talend.designer.core.model.utils.emf.talendfile.MetadataType) rawMetadata;
                    for (Object rawColumn : metadata.getColumn()) {
                        (input ? inputColumns : outputColumns)
                            .add(EcoreUtil.copy((org.eclipse.emf.ecore.EObject) rawColumn));
                    }
                    break;
                }
            }
            if (!keptNodeSet.isEmpty()) {
                for (Object rawNode : process.getNode()) {
                    NodeType node = (NodeType) rawNode;
                    if (!keptNodeSet.contains(uniqueName(node))) {
                        continue;
                    }
                    if (keptEdgeTarget != null && keptEdgeTarget.equals(uniqueName(node))) {
                        continue;
                    }
                    boolean flowFound = false;
                    for (Object rawMetadata : node.getMetadata()) {
                        org.talend.designer.core.model.utils.emf.talendfile.MetadataType metadata =
                            (org.talend.designer.core.model.utils.emf.talendfile.MetadataType) rawMetadata;
                        if ("FLOW".equals(metadata.getConnector())) {
                            flowFound = true;
                        }
                    }
                    if (!flowFound) {
                        org.talend.designer.core.model.utils.emf.talendfile.MetadataType created =
                            TalendFileFactory.eINSTANCE.createMetadataType();
                        created.setConnector("FLOW");
                        created.setName(uniqueName(node));
                        for (Object column : inputColumns) {
                            created.getColumn().add(EcoreUtil.copy((org.eclipse.emf.ecore.EObject) column));
                        }
                        node.getMetadata().add(created);
                        continue;
                    }
                    for (Object rawMetadata : node.getMetadata()) {
                        org.talend.designer.core.model.utils.emf.talendfile.MetadataType metadata =
                            (org.talend.designer.core.model.utils.emf.talendfile.MetadataType) rawMetadata;
                        if (!"FLOW".equals(metadata.getConnector())) {
                            continue;
                        }
                        metadata.getColumn().clear();
                        for (Object column : inputColumns) {
                            metadata.getColumn().add(EcoreUtil.copy((org.eclipse.emf.ecore.EObject) column));
                        }
                    }
                }
            }
            List<Object> staleMetadata = new ArrayList<>();
            for (Object rawMetadata : instance.getMetadata()) {
                org.talend.designer.core.model.utils.emf.talendfile.MetadataType metadata =
                    (org.talend.designer.core.model.utils.emf.talendfile.MetadataType) rawMetadata;
                if (metadata.getName() == null || !metadata.getName().equals(outputName)) {
                    if ("FLOW".equals(metadata.getConnector())) {
                        metadata.setName(instanceName);
                        metadata.getColumn().clear();
                        for (Object column : inputColumns) {
                            metadata.getColumn().add(EcoreUtil.copy((org.eclipse.emf.ecore.EObject) column));
                        }
                        continue;
                    }
                }
                staleMetadata.add(rawMetadata);
            }
            instance.getMetadata().removeAll(staleMetadata);
            if (template == null) {
                org.talend.designer.core.model.utils.emf.talendfile.MetadataType flowTable =
                    TalendFileFactory.eINSTANCE.createMetadataType();
                flowTable.setConnector("FLOW");
                flowTable.setName(instanceName);
                for (Object column : inputColumns) {
                    flowTable.getColumn().add(EcoreUtil.copy((org.eclipse.emf.ecore.EObject) column));
                }
                instance.getMetadata().add(flowTable);
            }
            org.talend.designer.core.model.utils.emf.talendfile.MetadataType outputTable =
                TalendFileFactory.eINSTANCE.createMetadataType();
            boolean sparkNativePort = keptEdge != null && jobletItem2 instanceof
                org.talend.designer.sparkjoblet.model.sparkJobletProperties.SparkJobletProcessItem;
            String declaredPort = null;
            for (Object rawPortNode : copiedJoblet.getJobletProcess().getJobletNodes()) {
                org.talend.designer.joblet.model.JobletNode portNode =
                    (org.talend.designer.joblet.model.JobletNode) rawPortNode;
                if ("OUTPUT".equals(portNode.getComponentName())) {
                    for (Object rawParameter : portNode.getElementParameter()) {
                        ElementParameterType parameter = (ElementParameterType) rawParameter;
                        if ("UNIQUE_NAME".equals(parameter.getName())) {
                            declaredPort = parameter.getValue();
                            break;
                        }
                    }
                    break;
                }
            }
            String requestedPhysical = Json.str(plan.get("physicalPort"));
            if (Boolean.TRUE.equals(plan.get("sparkNative")) && sparkNativePort && keptEdge != null
                && (requestedPhysical == null || requestedPhysical.isEmpty())) {
                throw new IllegalStateException("spark cut requires the physical output port");
            }
            if (Boolean.TRUE.equals(plan.get("sparkNative")) && sparkNativePort && keptEdge != null
                && Json.str(plan.get("upstreamMeta")) != null
                && !Json.str(plan.get("upstreamMeta")).isEmpty()) {
                String requestedUpstream = Json.str(plan.get("upstreamMeta"));
                boolean found = false;
                for (Object raw : process.getNode()) {
                    NodeType node = (NodeType) raw;
                    if (!uniqueName(node).equals(keptEdgeSource)) continue;
                    for (Object rawMetadata : node.getMetadata()) {
                        org.talend.designer.core.model.utils.emf.talendfile.MetadataType metadata =
                            (org.talend.designer.core.model.utils.emf.talendfile.MetadataType) rawMetadata;
                        if ("FLOW".equals(metadata.getConnector()) && requestedUpstream.equals(metadata.getName())) found = true;
                    }
                }
                if (!found) {
                    throw new IllegalStateException("upstream FLOW table " + requestedUpstream + " not found on " + keptEdgeSource);
                }
            }
            String requestedFlow = Json.str(plan.get("flowLabel"));
            if (requestedPhysical != null && !requestedPhysical.isEmpty()
                && (declaredPort == null || !declaredPort.equals(requestedPhysical))) {
                throw new IllegalStateException("physical output port " + requestedPhysical
                    + " does not match the joblet OUTPUT port " + declaredPort);
            }
            String portConnector = sparkNativePort
                ? (requestedPhysical != null && !requestedPhysical.isEmpty() ? requestedPhysical : declaredPort)
                : outputName;
            String flowLabel = requestedFlow != null && !requestedFlow.isEmpty() ? requestedFlow : outputName;
            outputTable.setConnector(portConnector);
            outputTable.setName(portConnector);
            outputTable.getColumn().addAll(outputColumns);
            instance.getMetadata().add(outputTable);

            int minX = Integer.MAX_VALUE;
            int minY = Integer.MAX_VALUE;
            for (Object raw : process.getNode()) {
                NodeType node = (NodeType) raw;
                if (selected.contains(uniqueName(node))) {
                    minX = Math.min(minX, node.getPosX());
                    minY = Math.min(minY, node.getPosY());
                }
            }
            if (minX == Integer.MAX_VALUE) {
                minX = 300;
                minY = 200;
            }
            instance.setPosX(minX);
            instance.setPosY(minY);

            List<Object> boundaryOriginals = new ArrayList<>();
            for (Object raw : staleConnections) {
                boundaryOriginals.add(EcoreUtil.copy((org.eclipse.emf.ecore.EObject) raw));
            }
            Set<Object> usedBoundary = new LinkedHashSet<>();
            List<org.talend.designer.core.model.utils.emf.talendfile.ConnectionType> rewired =
                new ArrayList<>();
            for (Map<String, Object> edge : inputEdges) {
                if (keptNodeSet.contains(String.valueOf(edge.get("to")))) {
                    continue;
                }
                org.talend.designer.core.model.utils.emf.talendfile.ConnectionType clone =
                    boundaryConnection(boundaryOriginals, usedBoundary,
                        Json.str(edge.get("from")), Json.str(edge.get("to")),
                        Json.str(edge.get("connector")), Json.str(edge.get("label")), false, instanceName);
                rewired.add(clone);
            }
            for (Map<String, Object> edge : outputEdges) {
                if (keptEdge != null && keptNodeSet.contains(Json.str(edge.get("from")))) {
                    continue;
                }
                org.talend.designer.core.model.utils.emf.talendfile.ConnectionType clone =
                    boundaryConnection(boundaryOriginals, usedBoundary,
                        Json.str(edge.get("from")), Json.str(edge.get("to")),
                        Json.str(edge.get("connector")), Json.str(edge.get("label")), true, instanceName);
                clone.setMetaname(outputName);
                if (sparkJoblet) {
                    // The external edge names the Spark joblet's physical OUTPUT port.
                    clone.setConnectorName(outputName);
                }
                clone.unsetOutputId();
                rewired.add(clone);
            }

            List<Object> removed = new ArrayList<>();
            for (Object raw : process.getNode()) {
                String unique = uniqueName((NodeType) raw);
                if (selected.contains(unique) && !keptNodeSet.contains(unique)) {
                    removed.add(raw);
                }
            }
            for (String keptName : keptNodeSet) {
                NodeType kept = null;
                for (Object raw : process.getNode()) {
                    if (keptName.equals(uniqueName((NodeType) raw))) {
                        kept = (NodeType) raw;
                        break;
                    }
                }
                if (kept == null) {
                    throw new IllegalStateException("fragment node disappeared: " + keptName);
                }
                assertActive(kept, "fragment node " + keptName);
                String wantedParameter = keptParameterMap.get(keptName);
                boolean applied = false;
                for (Object rawParam : kept.getElementParameter()) {
                    ElementParameterType parameter = (ElementParameterType) rawParam;
                    if ((wantedParameter == null && ("CODE".equals(parameter.getName())
                        || "SQL_QUERY".equals(parameter.getName())))
                        || (wantedParameter != null && wantedParameter.equals(parameter.getName()))) {
                        parameter.setValue(keptCodeMap.get(keptName));
                        applied = true;
                        break;
                    }
                }
                if (!applied) {
                    throw new IllegalStateException("fragment node has no CODE/SQL_QUERY: " + keptName);
                }
                setCheck(kept, "ACTIVATE", "true");
            }
            process.getConnection().removeAll(staleConnections);
            process.getNode().removeAll(removed);
            process.getNode().add(instance);
            process.getConnection().addAll(rewired);
            if (!keptNodeSet.isEmpty()) {
                String upstream = keptEdgeSource;
                if (upstream == null) {
                    for (Map<String, Object> edge : inputEdges) {
                        String from = Json.str(edge.get("from"));
                        if (from != null && keptNodeSet.contains(from)) {
                            upstream = from;
                            break;
                        }
                    }
                }
                if (upstream == null) {
                    upstream = keptNodeSet.iterator().next();
                }
                String upstreamTable = null;
                String cutKey = keptEdge == null ? null : ((org.talend.designer.core.model.utils.emf.talendfile.ConnectionType) keptEdge).getMetaname();
                for (Object raw : process.getNode()) {
                    NodeType node = (NodeType) raw;
                    if (!upstream.equals(uniqueName(node))) {
                        continue;
                    }
                    java.util.List<String> tables = new ArrayList<>();
                    for (Object rawMetadata : node.getMetadata()) {
                        org.talend.designer.core.model.utils.emf.talendfile.MetadataType metadata =
                            (org.talend.designer.core.model.utils.emf.talendfile.MetadataType) rawMetadata;
                        if ("FLOW".equals(metadata.getConnector())) {
                            tables.add(metadata.getName());
                        }
                    }
                    if (cutKey != null && tables.contains(cutKey)) {
                        upstreamTable = cutKey;
                    } else if (tables.size() == 1) {
                        upstreamTable = tables.get(0);
                    } else {
                        throw new IllegalStateException("ambiguous upstream FLOW table on " + upstream);
                    }
                    break;
                }
                org.talend.designer.core.model.utils.emf.talendfile.ConnectionType intoInstance =
                    connection(upstream, instanceName, "FLOW", inputName);
                if (upstreamTable != null) {
                    intoInstance.setMetaname(upstreamTable);
                }
                process.getConnection().add(intoInstance);
                if (keptEdgeTarget != null) {
                    org.talend.designer.core.model.utils.emf.talendfile.ConnectionType toKept =
                        connection(instanceName, keptEdgeTarget, portConnector, flowLabel);
                    toKept.setMetaname(portConnector);
                    toKept.unsetOutputId();
                    process.getConnection().add(toKept);
                }
            }

            try {
                ProxyRepositoryFactory.getInstance().save(item, true);
            } catch (Throwable problem) {
                boolean restored = reloadModel(item);
                throw new IllegalStateException(String.valueOf(problem)
                    + (restored ? "" : "; the source model could not be reloaded and needs a reopen"), problem);
            }
            return "{\"ok\":true,\"source\":" + quote(object.getLabel())
                + ",\"instance\":" + quote(instanceName)
                + ",\"removedNodes\":" + removed.size()
                + ",\"removedConnections\":" + staleConnections.size()
                + ",\"wired\":" + rewired.size()
                + ",\"revision\":" + quote(modelRevision(item)) + "}";
        });
    }

        }
    private static List<Object> edgeList(Map<String, Object> boundary, String key) {
        return boundary.get(key) instanceof List ? Json.list(boundary.get(key)) : Collections.emptyList();
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean uniqueUsed(ProcessType process, String unique) {
        return uniqueTaken(process, unique);
    }

    private static boolean uniqueTaken(ProcessType process, String unique) {
        for (Object raw : process.getNode()) {
            if (unique.equals(uniqueName((NodeType) raw))) {
                return true;
            }
        }
        if (process instanceof org.talend.designer.joblet.model.JobletProcess jobletProcess) {
            for (Object raw : jobletProcess.getJobletNodes()) {
                if (unique.equals(uniqueName((NodeType) raw))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void assertActive(NodeType node, String what) {
        for (Object raw : node.getElementParameter()) {
            ElementParameterType parameter = (ElementParameterType) raw;
            if ("ACTIVATE".equals(parameter.getName()) && !"true".equals(parameter.getValue())) {
                throw new IllegalStateException(what + " is inactive; enable it or leave it out of the extraction");
            }
        }
    }

    private static void setCheck(NodeType node, String name, String value) {
        for (Object raw : node.getElementParameter()) {
            ElementParameterType parameter = (ElementParameterType) raw;
            if (name.equals(parameter.getName())) {
                parameter.setValue(value);
                return;
            }
        }
        node.getElementParameter().add(param(name, "CHECK", value));
    }

    private static void setParamTyped(NodeType node, String name, String field, String value) {
        for (Object raw : node.getElementParameter()) {
            ElementParameterType parameter = (ElementParameterType) raw;
            if (name.equals(parameter.getName())) {
                parameter.setField(field);
                parameter.setValue(value);
                return;
            }
        }
        node.getElementParameter().add(param(name, field, value));
    }

    private static void setParameter(NodeType node, String name, String value) {
        for (Object raw : node.getElementParameter()) {
            ElementParameterType parameter = (ElementParameterType) raw;
            if (name.equals(parameter.getName())) {
                parameter.setValue(value);
                return;
            }
        }
        node.getElementParameter().add(param(name, "TEXT", value));
    }

    private static org.talend.designer.core.model.utils.emf.talendfile.ConnectionType connection(
            String from, String to, String connector, String label) {
        org.talend.designer.core.model.utils.emf.talendfile.ConnectionType connection =
            TalendFileFactory.eINSTANCE.createConnectionType();
        connection.setSource(from);
        connection.setTarget(to);
        connection.setConnectorName(connector == null || connector.isEmpty() ? "FLOW" : connector);
        connection.setLabel(label == null ? "" : label);
        return connection;
    }


    private static org.talend.designer.core.model.utils.emf.talendfile.ConnectionType boundaryConnection(
            List<?> pool, Set<Object> used, String from, String to, String connector, String label,
            boolean swapSource, String endpoint) {
        org.talend.designer.core.model.utils.emf.talendfile.ConnectionType fallback = null;
        for (Object raw : pool) {
            if (used.contains(raw)) {
                continue;
            }
            org.talend.designer.core.model.utils.emf.talendfile.ConnectionType candidate =
                (org.talend.designer.core.model.utils.emf.talendfile.ConnectionType) raw;
            if (!from.equals(candidate.getSource()) || !to.equals(candidate.getTarget())) {
                continue;
            }
            String wantedConnector = connector == null || connector.isEmpty() ? "FLOW" : connector;
            if (!wantedConnector.equals(candidate.getConnectorName())) {
                continue;
            }
            if (label != null && !label.isEmpty() && !label.equals(candidate.getLabel())) {
                String candidateLabel = candidate.getLabel();
                if (candidateLabel == null || candidateLabel.isEmpty()) {
                    fallback = fallback == null ? candidate : fallback;
                }
                continue;
            }
            used.add(raw);
            org.talend.designer.core.model.utils.emf.talendfile.ConnectionType copy =
                (org.talend.designer.core.model.utils.emf.talendfile.ConnectionType) EcoreUtil.copy(candidate);
            if (swapSource) {
                copy.setSource(endpoint);
            } else {
                copy.setTarget(endpoint);
            }
            return copy;
        }
        if (fallback != null) {
            used.add(fallback);
            org.talend.designer.core.model.utils.emf.talendfile.ConnectionType copy =
                (org.talend.designer.core.model.utils.emf.talendfile.ConnectionType) EcoreUtil.copy(fallback);
            if (swapSource) {
                copy.setSource(endpoint);
            } else {
                copy.setTarget(endpoint);
            }
            return copy;
        }
        throw new IllegalStateException("no original connection for boundary edge "
            + from + " -> " + to + " (" + connector + ", " + label + "); refusing to rebuild it");
    }

    private static String createJob(String arg) throws Exception {
        String[] parts = arg.split("\\s+");
        if (parts.length < 1 || parts[0].isEmpty()) {
            return "{\"ok\":false,\"error\":\"createJob needs <label> [source]\"}";
        }
        String label = parts[0];
        String source = parts.length > 1 ? parts[1] : null;
        if (!label.matches("[A-Za-z0-9_.-]+")) {
            return "{\"ok\":false,\"error\":\"unsafe label: " + label + "\"}";
        }
        return ui(() -> {
            ProxyRepositoryFactory factory = ProxyRepositoryFactory.getInstance();
            ProcessItem sourceItem = null;
            if (source != null && !source.isEmpty()) {
                Item candidate = findObject(source).getProperty().getItem();
                if (!(candidate instanceof ProcessItem processItem) || processItem.getProcess() == null) {
                    return "{\"ok\":false,\"error\":\"source is not a job design\"}";
                }
                sourceItem = processItem;
            }
            org.talend.core.model.properties.Property property =
                org.talend.core.model.properties.PropertiesFactory.eINSTANCE.createProperty();
            property.setId(java.util.UUID.randomUUID().toString());
            property.setLabel(label);
            property.setDisplayName(label);
            property.setVersion("0.1");
            property.setStatusCode("DEFAULT");
            if (sourceItem != null) {
                for (Object rawEntry : sourceItem.getProperty().getAdditionalProperties()) {
                    org.eclipse.emf.common.util.BasicEMap.Entry<String, String> entry =
                        (org.eclipse.emf.common.util.BasicEMap.Entry<String, String>) rawEntry;
                    property.getAdditionalProperties().put(entry.getKey(), entry.getValue());
                }
            }
            // The repository and generator dispatch on the native EMF item class, not jobType alone.
            ProcessItem item = sourceItem == null
                ? org.talend.core.model.properties.PropertiesFactory.eINSTANCE.createProcessItem()
                : (ProcessItem) EcoreUtil.create(sourceItem.eClass());
            ProcessType process = sourceItem == null
                ? TalendFileFactory.eINSTANCE.createProcessType()
                : EcoreUtil.copy(sourceItem.getProcess());
            item.setProcess(process);
            property.setItem(item);
            item.setProperty(property);
            factory.create(item, new org.eclipse.core.runtime.Path(""));
            factory.save(item, true);
            return "{\"ok\":true,\"id\":" + quote(property.getId())
                + ",\"label\":" + quote(property.getLabel())
                + ",\"nodes\":" + process.getNode().size()
                + ",\"connections\":" + process.getConnection().size()
                + ",\"from\":" + quote(source) + "}";
        });
    }

    private static org.talend.designer.core.model.utils.emf.talendfile.ColumnType columnFrom(Map<String, Object> spec) {
        org.talend.designer.core.model.utils.emf.talendfile.ColumnType column =
            TalendFileFactory.eINSTANCE.createColumnType();
        String name = Json.str(spec.get("name"));
        String type = Json.str(spec.get("type"));
        column.setName(name == null ? "column" : name);
        column.setType(type == null || type.isEmpty() ? "id_String" : type);
        column.setLength(Json.intValue(spec.get("length"), -1));
        column.setPrecision(Json.intValue(spec.get("precision"), -1));
        column.setNullable(!"false".equals(String.valueOf(spec.get("nullable"))));
        column.setKey("true".equals(String.valueOf(spec.get("key"))));
        String pattern = Json.str(spec.get("pattern"));
        column.setPattern(pattern == null ? "" : pattern);
        String comment = Json.str(spec.get("comment"));
        column.setComment(comment == null ? "" : comment);
        String sourceType = Json.str(spec.get("sourceType"));
        column.setSourceType(sourceType == null ? "" : sourceType);
        return column;
    }

    private static String fillJoblet(String payload) throws Exception {
        Map<String, Object> plan = Json.map(Json.parse(payload));
        String source = Json.str(plan.get("source"));
        String targetRef = Json.str(plan.get("targetId"));
        if (targetRef == null) {
            targetRef = Json.str(plan.get("target"));
        }
        final String targetName = targetRef;
        List<Object> ids = Json.list(plan.get("nodes"));
        if (source == null || targetName == null || ids == null || ids.isEmpty()) {
            return "{\"ok\":false,\"error\":\"fillJoblet needs source, target and nodes\"}";
        }
        if (!Boolean.TRUE.equals(plan.get("confirm"))) {
            return "{\"ok\":false,\"error\":\"write refused: pass confirm=true explicitly\"}";
        }
        List<Object> fragments = plan.get("fragments") instanceof List ? Json.list(plan.get("fragments")) : Collections.emptyList();
        Map<String, String> fragmentCode = new LinkedHashMap<>();
        Map<String, String> fragmentParameter = new LinkedHashMap<>();
        for (Object rawFragment : fragments) {
            Map<String, Object> fragment = Json.map(rawFragment);
            String fragmentNode = Json.str(fragment.get("node"));
            String jobletCode = Json.str(fragment.get("jobletCode"));
            String sourceCode = Json.str(fragment.get("sourceCode"));
            java.util.regex.Pattern content = java.util.regex.Pattern.compile(
                "[^\\s\\u0085\\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff\"'`]");
            boolean jobletContent = jobletCode != null && content.matcher(jobletCode).find();
            boolean sourceContent = sourceCode != null && content.matcher(sourceCode).find();
            if (fragmentNode == null || !jobletContent || !sourceContent) {
                return "{\"ok\":false,\"error\":\"each fragment needs a non-empty node, jobletCode and sourceCode (run the plan first)\"}";
            }
            if (fragmentCode.put(fragmentNode, jobletCode) != null) {
                return "{\"ok\":false,\"error\":\"duplicate fragment node: " + fragmentNode + "\"}";
            }
            String explicitParameter = Json.str(fragment.get("parameter"));
            if (explicitParameter != null && !explicitParameter.isEmpty()) {
                fragmentParameter.put(fragmentNode, explicitParameter);
            }
        }

        Set<String> selected = new LinkedHashSet<>();
        for (Object id : ids) {
            selected.add(String.valueOf(id));
        }
        Map<String, Object> ports = plan.get("ports") instanceof Map ? Json.map(plan.get("ports")) : Collections.emptyMap();
        Map<String, Object> boundary = plan.get("boundary") instanceof Map ? Json.map(plan.get("boundary")) : Collections.emptyMap();
        String expectedRevision = Json.str(plan.get("expectedRevision"));
        String expectedVersion = Json.str(plan.get("expectedVersion"));
        String targetId = Json.str(plan.get("targetId"));
        String sourceId = Json.str(plan.get("sourceId"));
        synchronized (WRITE_LOCK) {
        return ui(() -> {
            IRepositoryViewObject sourceObject = sourceId == null || sourceId.isEmpty()
                ? findObject(source)
                : findObjectById(sourceId);
            if (targetId == null || targetId.isEmpty()) {
                throw new IllegalStateException("targetId is required: pass the id returned by createJoblet");
            }
            IRepositoryViewObject targetObject = findObjectById(targetId);
            if (isOpen(targetObject.getId())) {
                throw new IllegalStateException("target editor is open: close it first");
            }
            if (sourceObject.getId().equals(targetObject.getId())) {
                throw new IllegalStateException("target is the source item itself");
            }
            for (String fragmentNode : fragmentCode.keySet()) {
                if (!selected.contains(fragmentNode)) {
                    throw new IllegalStateException("fragment node is not in the selection: " + fragmentNode);
                }
            }
            Item sourceItem = sourceObject.getProperty().getItem();
            if (expectedRevision == null || expectedRevision.isEmpty()) {
                throw new IllegalStateException("expectedRevision is required");
            }
            if (!expectedRevision.equals(modelRevision(sourceItem))) {
                throw new IllegalStateException("source revision changed since the plan was built");
            }
            Item targetItem = targetObject.getProperty().getItem();
            if (!(targetItem instanceof org.talend.core.model.properties.JobletProcessItem targetJoblet)) {
                throw new IllegalStateException("target is not a joblet: " + targetItem.getClass().getSimpleName());
            }
            if (expectedVersion == null || expectedVersion.isEmpty()) {
                throw new IllegalStateException("expectedVersion is required");
            }
            if (!expectedVersion.equals(targetObject.getVersion())) {
                throw new IllegalStateException("target version changed: expected " + expectedVersion
                    + ", actual " + targetObject.getVersion());
            }
            ProcessType sourceProcess = sourceItem instanceof JobletProcessItem jobletSource
                ? jobletSource.getJobletProcess()
                : ((ProcessItem) sourceItem).getProcess();
            String jobletKind = Json.str(plan.get("jobletKind"));
            boolean sparkTarget = targetItem.getClass().getName().contains("SparkJoblet");
            if (jobletKind != null && !jobletKind.isEmpty()) {
                boolean wantSpark = "spark".equalsIgnoreCase(jobletKind);
                if (wantSpark != sparkTarget) {
                    throw new IllegalStateException("target joblet kind mismatch: wanted " + jobletKind
                        + ", got " + targetItem.getClass().getSimpleName());
                }
            }
            org.talend.designer.joblet.model.JobletProcess targetProcess = targetJoblet.getJobletProcess();
            boolean sourceSpark = sourceItem.getClass().getName().contains("SparkJoblet")
                || "Spark".equalsIgnoreCase(sourceProcess.getFramework());
            boolean targetSpark = targetItem.getClass().getName().contains("SparkJoblet");
            if (sourceSpark != targetSpark) {
                throw new IllegalStateException("source is " + (sourceSpark ? "Spark" : "Standard")
                    + " but the target joblet is " + (targetSpark ? "Spark" : "Standard"));
            }

            List<NodeType> nodeCopies = new ArrayList<>();
            for (Object raw : sourceProcess.getNode()) {
                NodeType node = (NodeType) raw;
                String unique = uniqueName(node);
                if (unique == null || !selected.contains(unique)) {
                    continue;
                }
                assertActive(node, "node " + unique);
                NodeType copy = (NodeType) EcoreUtil.copy(node);
                String movedCode = fragmentCode.get(unique);
                if (movedCode != null) {
                    boolean applied = false;
                    String wantedParameter = fragmentParameter.get(unique);
                    for (Object rawParam : copy.getElementParameter()) {
                        ElementParameterType parameter = (ElementParameterType) rawParam;
                        boolean matches = wantedParameter != null
                            ? wantedParameter.equals(parameter.getName())
                            : ("CODE".equals(parameter.getName()) || "SQL_QUERY".equals(parameter.getName()));
                        if (matches) {
                            parameter.setValue(movedCode);
                            applied = true;
                            break;
                        }
                    }
                    if (!applied) {
                        throw new IllegalStateException("fragment node has no CODE/SQL_QUERY: " + unique);
                    }
                    setCheck(copy, "ACTIVATE", "true");
                    List<Object> declared = new ArrayList<>();
                    Map<String, Object> outputSpec = ports.get("output") instanceof Map ? Json.map(ports.get("output")) : null;
                    if (outputSpec != null && outputSpec.get("columns") instanceof List) {
                        declared = Json.list(outputSpec.get("columns"));
                    }
                    boolean producesBoundary = false;
                    for (Object rawEdge : Json.list(plan.get("boundary") instanceof Map
                            ? Json.map(plan.get("boundary")).get("outputs") : Collections.emptyList())) {
                        Map<String, Object> edge = Json.map(rawEdge);
                        if (unique.equals(Json.str(edge.get("from")))) {
                            producesBoundary = true;
                            break;
                        }
                    }
                    boolean flowSeen = false;
                    for (Object rawMetadata : copy.getMetadata()) {
                        org.talend.designer.core.model.utils.emf.talendfile.MetadataType metadata =
                            (org.talend.designer.core.model.utils.emf.talendfile.MetadataType) rawMetadata;
                        if (!"FLOW".equals(metadata.getConnector())) {
                            continue;
                        }
                        flowSeen = true;
                        if (!producesBoundary) {
                            break;
                        }
                        metadata.getColumn().clear();
                        for (Object rawColumn : declared) {
                            metadata.getColumn().add(columnFrom(Json.map(rawColumn)));
                        }
                    }
                    if (!flowSeen && !declared.isEmpty() && producesBoundary) {
                        org.talend.designer.core.model.utils.emf.talendfile.MetadataType created =
                            TalendFileFactory.eINSTANCE.createMetadataType();
                        created.setConnector("FLOW");
                        created.setName(unique);
                        for (Object rawColumn : declared) {
                            created.getColumn().add(columnFrom(Json.map(rawColumn)));
                        }
                        copy.getMetadata().add(created);
                    }
                }
                nodeCopies.add(copy);
            }
            if (nodeCopies.size() != selected.size()) {
                throw new IllegalStateException("selected " + selected.size() + " nodes, copied "
                    + nodeCopies.size() + "; the source does not contain all of them");
            }
            Set<String> copiedNames = new LinkedHashSet<>();
            for (NodeType node : nodeCopies) {
                copiedNames.add(uniqueName(node));
            }

            List<Map<String, Object>> inputEdges = new ArrayList<>();
            for (Object raw : Json.list(boundary.get("inputs"))) {
                Map<String, Object> edge = Json.map(raw);
                String from = Json.str(edge.get("from"));
                String to = Json.str(edge.get("to"));
                if (to == null || !copiedNames.contains(to)) {
                    throw new IllegalStateException("boundary input target is not in the selection: " + to);
                }
                if (from != null && copiedNames.contains(from)) {
                    throw new IllegalStateException("boundary input source is inside the selection: " + from);
                }
                inputEdges.add(edge);
            }
            List<Map<String, Object>> outputEdges = new ArrayList<>();
            for (Object raw : Json.list(boundary.get("outputs"))) {
                Map<String, Object> edge = Json.map(raw);
                String from = Json.str(edge.get("from"));
                String to = Json.str(edge.get("to"));
                if (from == null || !copiedNames.contains(from)) {
                    throw new IllegalStateException("boundary output source is not in the selection: " + from);
                }
                if (to != null && copiedNames.contains(to)) {
                    throw new IllegalStateException("boundary output target is inside the selection: " + to);
                }
                outputEdges.add(edge);
            }

            List<org.talend.designer.core.model.utils.emf.talendfile.ConnectionType> connectionCopies = new ArrayList<>();
            for (Object raw : sourceProcess.getConnection()) {
                org.talend.designer.core.model.utils.emf.talendfile.ConnectionType connection =
                    (org.talend.designer.core.model.utils.emf.talendfile.ConnectionType) raw;
                String from = connection.getSource();
                String to = connection.getTarget();
                if (from == null || to == null || !copiedNames.contains(from) || !copiedNames.contains(to)) {
                    continue;
                }
                connectionCopies.add((org.talend.designer.core.model.utils.emf.talendfile.ConnectionType)
                    EcoreUtil.copy(connection));
            }

            List<org.talend.designer.joblet.model.JobletNode> portNodes = new ArrayList<>();
            Map<String, String> portNames = new LinkedHashMap<>();
            for (String direction : new String[] { "input", "output" }) {
                Map<String, Object> spec = ports.get(direction) instanceof Map ? Json.map(ports.get(direction)) : null;
                if (spec == null) {
                    continue;
                }
                String name = Json.str(spec.get("name"));
                if (direction.equals("output")) {
                    String physical = Json.str(spec.get("physical"));
                    if (physical != null && !physical.isEmpty()) {
                        name = physical;
                    }
                }
                if (name == null || name.isEmpty()) {
                    name = direction.equals("input") ? "INPUT_1" : "OUTPUT_1";
                }
                if (copiedNames.contains(name) || portNames.containsValue(name)) {
                    throw new IllegalStateException("port name is taken: " + name);
                }
                org.talend.designer.joblet.model.JobletNode port =
                    org.talend.designer.joblet.model.JobletFactory.eINSTANCE.createJobletNode();
                port.setComponentName(direction.equals("input") ? "INPUT" : "OUTPUT");
                port.setComponentVersion("0.1");
                port.setInput(direction.equals("input"));
                port.setPosX(direction.equals("input") ? 150 : 900);
                port.setPosY(direction.equals("input") ? 100 : 250);
                port.getElementParameter().add(param("UNIQUE_NAME", "TEXT", name));
                port.getElementParameter().add(param("STARTABLE", "CHECK", direction.equals("input") ? "true" : "false"));
                port.getElementParameter().add(param("START", "CHECK", direction.equals("input") ? "true" : "false"));
                port.getElementParameter().add(param("LABEL", "TEXT", "__UNIQUE_NAME__"));
                port.getElementParameter().add(param("HINT", "TEXT", "__UNIQUE_NAME__"));
                port.getElementParameter().add(param("CONNECTION_FORMAT", "TEXT", "row"));
                port.getElementParameter().add(param("INFORMATION", "CHECK", "false"));
                port.getElementParameter().add(param("COMMENT", "MEMO", ""));
                org.talend.designer.core.model.utils.emf.talendfile.MetadataType metadata =
                    TalendFileFactory.eINSTANCE.createMetadataType();
                metadata.setConnector("FLOW");
                metadata.setName(name);
                List<Object> columns = spec.get("columns") instanceof List ? Json.list(spec.get("columns")) : Collections.emptyList();
                for (Object rawColumn : columns) {
                    Map<String, Object> columnSpec = Json.map(rawColumn);
                    org.talend.designer.core.model.utils.emf.talendfile.ColumnType column =
                        TalendFileFactory.eINSTANCE.createColumnType();
                    String columnName = Json.str(columnSpec.get("name"));
                    String columnType = Json.str(columnSpec.get("type"));
                    column.setName(columnName == null ? "column" : columnName);
                    column.setType(columnType == null ? "id_String" : columnType);
                    column.setLength(Json.intValue(columnSpec.get("length"), -1));
                    column.setPrecision(Json.intValue(columnSpec.get("precision"), -1));
                    column.setNullable(!"false".equals(String.valueOf(columnSpec.get("nullable"))));
                    column.setKey("true".equals(String.valueOf(columnSpec.get("key"))));
                    String pattern = Json.str(columnSpec.get("pattern"));
                    column.setPattern(pattern == null ? "" : pattern);
                    String comment = Json.str(columnSpec.get("comment"));
                    column.setComment(comment == null ? "" : comment);
                    String sourceType = Json.str(columnSpec.get("sourceType"));
                    column.setSourceType(sourceType == null ? "" : sourceType);
                    metadata.getColumn().add(column);
                }
                port.getMetadata().add(metadata);
                portNodes.add(port);
                portNames.put(direction, name);
            }

            if (!fragmentCode.isEmpty()) {
                if (inputEdges.isEmpty()) {
                    throw new IllegalStateException("the fragment node has no incoming edge; the joblet INPUT would be unconnected");
                }
                for (Map<String, Object> edge : inputEdges) {
                    String target = String.valueOf(edge.get("to"));
                    if (!fragmentCode.containsKey(target)) {
                        throw new IllegalStateException("the INPUT edge feeds " + target
                            + ", not the fragment node; the joblet INPUT would be unconnected");
                    }
                }
            }
            if (outputEdges.size() > 1) {
                throw new IllegalStateException("more than one output boundary edge; one OUTPUT port cannot carry them");
            }
            Set<String> inputStreams = new LinkedHashSet<>();
            for (Map<String, Object> edge : inputEdges) {
                inputStreams.add(Json.str(edge.get("from")) + "|" + Json.str(edge.get("label")));
            }
            if (inputStreams.size() > 1) {
                throw new IllegalStateException("several input streams (" + inputStreams
                    + "); one INPUT port cannot tell them apart");
            }
            List<Object> crossing = new ArrayList<>();
            Set<Map<String, Object>> consumedEdges = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            for (Object raw : sourceProcess.getConnection()) {
                org.talend.designer.core.model.utils.emf.talendfile.ConnectionType connection =
                    (org.talend.designer.core.model.utils.emf.talendfile.ConnectionType) raw;
                boolean fromIn = selected.contains(connection.getSource());
                boolean toIn = selected.contains(connection.getTarget());
                if (fromIn == toIn) {
                    continue;
                }
                crossing.add(connection);
                boolean toInside = selected.contains(connection.getTarget());
                List<Map<String, Object>> pool = toInside ? inputEdges : outputEdges;
                Map<String, Object> match = null;
                for (Map<String, Object> edge : pool) {
                    if (consumedEdges.contains(edge)) {
                        continue;
                    }
                    if (!String.valueOf(edge.get("from")).equals(connection.getSource())
                        || !String.valueOf(edge.get("to")).equals(connection.getTarget())) {
                        continue;
                    }
                    String edgeConnector = Json.str(edge.get("connector"));
                    if (edgeConnector != null && !edgeConnector.isEmpty()
                        && !edgeConnector.equals(connection.getConnectorName())) {
                        continue;
                    }
                    String edgeLabel = Json.str(edge.get("label"));
                    if (edgeLabel != null && !edgeLabel.isEmpty()
                        && !edgeLabel.equals(connection.getLabel())) {
                        continue;
                    }
                    match = edge;
                    break;
                }
                if (match == null) {
                    throw new IllegalStateException("boundary is incomplete: crossing connection "
                        + connection.getSource() + " -> " + connection.getTarget()
                        + " (" + connection.getConnectorName() + ", " + connection.getLabel()
                        + ") has no distinct plan entry");
                }
                consumedEdges.add(match);
            }
            if (consumedEdges.size() != inputEdges.size() + outputEdges.size()) {
                throw new IllegalStateException("boundary lists entries that do not exist between the selection and the rest");
            }

            int incomingCount = 0;
            Set<String> realStreams = new LinkedHashSet<>();
            for (Object raw : crossing) {
                org.talend.designer.core.model.utils.emf.talendfile.ConnectionType connection =
                    (org.talend.designer.core.model.utils.emf.talendfile.ConnectionType) raw;
                if (selected.contains(connection.getTarget()) && !selected.contains(connection.getSource())) {
                    incomingCount++;
                    realStreams.add(connection.getSource() + "|" + connection.getLabel());
                }
            }
            if (incomingCount > 1) {
                throw new IllegalStateException("more than one incoming boundary edge (" + incomingCount
                    + "); one INPUT port cannot carry them");
            }

            Set<Object> usedConnections = new LinkedHashSet<>();
            List<org.talend.designer.core.model.utils.emf.talendfile.ConnectionType> wiredConnections =
                new ArrayList<>();
            for (Map<String, Object> edge : inputEdges) {
                String port = portNames.get("input");
                if (port == null) {
                    throw new IllegalStateException("input edge without an INPUT port");
                }
                org.talend.designer.core.model.utils.emf.talendfile.ConnectionType clone =
                    boundaryConnection(crossing, usedConnections,
                        Json.str(edge.get("from")), Json.str(edge.get("to")),
                        Json.str(edge.get("connector")), Json.str(edge.get("label")), true, port);
                clone.setConnectorName("FLOW");
                clone.setMetaname(port);
                wiredConnections.add(clone);
            }
            for (Map<String, Object> edge : outputEdges) {
                String port = portNames.get("output");
                if (port == null) {
                    throw new IllegalStateException("output edge without an OUTPUT port");
                }
                org.talend.designer.core.model.utils.emf.talendfile.ConnectionType clone =
                    boundaryConnection(crossing, usedConnections,
                        Json.str(edge.get("from")), Json.str(edge.get("to")),
                        Json.str(edge.get("connector")), Json.str(edge.get("label")), false, port);
                wiredConnections.add(clone);
            }

            boolean targetHasContent = !targetProcess.getNode().isEmpty()
                || !targetProcess.getConnection().isEmpty()
                || !targetProcess.getContext().isEmpty()
                || !targetProcess.getJobletNodes().isEmpty();
            if (targetHasContent && !Boolean.TRUE.equals(plan.get("overwrite"))) {
                throw new IllegalStateException("target joblet is not empty; pass overwrite=true to replace its content");
            }

            targetProcess.getNode().clear();
            targetProcess.getConnection().clear();
            targetProcess.getContext().clear();
            targetProcess.getJobletNodes().clear();

            for (Object context : sourceProcess.getContext()) {
                targetProcess.getContext().add(EcoreUtil.copy((ContextType) context));
            }
            if (targetProcess.getContext().isEmpty()) {
                ContextType context = TalendFileFactory.eINSTANCE.createContextType();
                context.setName("Default");
                targetProcess.getContext().add(context);
            }
            targetProcess.setJobType(sourceProcess.getJobType());
            targetProcess.setFramework(sourceProcess.getFramework());
            String defaultContext = sourceProcess.getDefaultContext();
            targetProcess.setDefaultContext(defaultContext == null || defaultContext.isEmpty() ? "Default" : defaultContext);
            targetProcess.getNode().addAll(nodeCopies);
            targetProcess.getConnection().addAll(connectionCopies);
            targetProcess.getJobletNodes().addAll(portNodes);

            targetProcess.getConnection().addAll(wiredConnections);

            try {
                ProxyRepositoryFactory.getInstance().save(targetItem, true);
            } catch (Throwable problem) {
                boolean restored = reloadModel(targetItem);
                throw new IllegalStateException(String.valueOf(problem)
                    + (restored ? "" : "; the target model could not be reloaded and needs a reopen"), problem);
            }
            java.util.TreeSet<String> fragmentSignature = new java.util.TreeSet<>();
            for (Object rawFragment : fragments) {
                Map<String, Object> fragment = Json.map(rawFragment);
                fragmentSignature.add(Json.str(fragment.get("node")) + ":"
                    + Json.str(fragment.get("parameter")) + ":"
                    + sha256Hex(Json.str(fragment.get("jobletCode"))) + ":"
                    + sha256Hex(Json.str(fragment.get("sourceCode"))));
            }
            String receipt = sha256Hex(String.join("|", String.valueOf(sourceObject.getId()),
                expectedRevision, String.valueOf(targetObject.getId()), modelRevision(targetItem),
                String.join(",", new java.util.TreeSet<>(selected)), String.join(",", fragmentSignature)));
            FILL_RECEIPTS.put(receipt, String.join("|", String.valueOf(sourceObject.getId()),
                expectedRevision, String.valueOf(targetObject.getId()), modelRevision(targetItem),
                String.join(",", new java.util.TreeSet<>(selected)), String.join(",", fragmentSignature)));
            return "{\"ok\":true,\"receipt\":" + quote(receipt) + ",\"target\":" + quote(targetObject.getLabel())
                + ",\"nodes\":" + nodeCopies.size()
                + ",\"connections\":" + connectionCopies.size()
                + ",\"ports\":" + portNodes.size()
                + ",\"wired\":" + wiredConnections.size()
                + ",\"revision\":" + quote(modelRevision(targetItem)) + "}";
        });
    }

        }


    private static String setNodeCode(String payload) throws Exception {
        Map<String, Object> plan = Json.map(Json.parse(payload));
        String itemRef = Json.str(plan.get("item"));
        String nodeName = Json.str(plan.get("node"));
        String parameter = Json.str(plan.get("parameter"));
        String value = Json.str(plan.get("value"));
        String expectedRevision = Json.str(plan.get("expectedRevision"));
        if (itemRef == null || nodeName == null || parameter == null || value == null) {
            return "{\"ok\":false,\"error\":\"setNodeCode needs item, node, parameter, value\"}";
        }
        if (!"CODE".equals(parameter) && !"SQL_QUERY".equals(parameter)) {
            return "{\"ok\":false,\"error\":\"setNodeCode only writes CODE or SQL_QUERY\"}";
        }
        if (!Boolean.TRUE.equals(plan.get("confirm"))) {
            return "{\"ok\":false,\"error\":\"write refused: pass confirm=true explicitly\"}";
        }
        synchronized (WRITE_LOCK) {
            return ui(() -> {
                IRepositoryViewObject object = findObject(itemRef);
                Item item = object.getProperty().getItem();
                if (expectedRevision != null && !expectedRevision.isEmpty()
                    && !expectedRevision.equals(modelRevision(item))) {
                    throw new IllegalStateException("revision changed since the plan");
                }
                if (isOpen(object.getId())) {
                    throw new IllegalStateException("editor is open: close it first");
                }
                org.talend.designer.core.model.utils.emf.talendfile.ProcessType process =
                    item instanceof org.talend.core.model.properties.JobletProcessItem joblet
                        ? joblet.getJobletProcess()
                        : item instanceof ProcessItem processItem ? processItem.getProcess() : null;
                if (process == null) {
                    return "{\"ok\":false,\"error\":\"unsupported item type: "
                        + item.getClass().getSimpleName() + "\"}";
                }
                for (Object rawNode : process.getNode()) {
                    NodeType node = (NodeType) rawNode;
                    if (!nodeName.equals(uniqueName(node))) {
                        continue;
                    }
                    for (Object rawParameter : node.getElementParameter()) {
                        ElementParameterType element = (ElementParameterType) rawParameter;
                        if (parameter.equals(element.getName())) {
                            element.setValue(value);
                            ProxyRepositoryFactory.getInstance().save(item, true);
                            return "{\"ok\":true,\"item\":" + quote(object.getLabel())
                                + ",\"node\":" + quote(nodeName)
                                + ",\"parameter\":" + quote(parameter)
                                + ",\"revision\":" + quote(modelRevision(item)) + "}";
                        }
                    }
                    return "{\"ok\":false,\"error\":\"node has no " + parameter + ": " + nodeName + "\"}";
                }
                return "{\"ok\":false,\"error\":\"node not found: " + nodeName + "\"}";
            });
        }
    }

    private static String cloneJoblet(String arg) throws Exception {
        String[] parts = arg.split("\\s+");
        if (parts.length < 2) {
            return "{\"ok\":false,\"error\":\"cloneJoblet needs <source> <newLabel>\"}";
        }
        String label = parts[1];
        if (!label.matches("[A-Za-z0-9_.-]+")) {
            return "{\"ok\":false,\"error\":\"unsafe label: " + label + "\"}";
        }
        synchronized (WRITE_LOCK) {
            return ui(() -> {
                ProxyRepositoryFactory factory = ProxyRepositoryFactory.getInstance();
                IRepositoryViewObject sourceObject = findObject(parts[0]);
                Item sourceItem = sourceObject.getProperty().getItem();
                if (!(sourceItem instanceof org.talend.designer.sparkjoblet.model.sparkJobletProperties.SparkJobletProcessItem sparkSource)) {
                    return "{\"ok\":false,\"error\":\"source is not a spark joblet: " + sourceItem.getClass().getSimpleName() + "\"}";
                }
                org.talend.core.model.properties.Property sourceProperty = sourceItem.getProperty();
                org.talend.core.model.properties.Property property =
                    org.talend.core.model.properties.PropertiesFactory.eINSTANCE.createProperty();
                property.setId(java.util.UUID.randomUUID().toString());
                property.setLabel(label);
                property.setDisplayName(label);
                property.setVersion("0.1");
                property.setStatusCode(sourceProperty.getStatusCode());
                property.setAuthor(sourceProperty.getAuthor());
                for (Object rawEntry : sourceProperty.getAdditionalProperties()) {
                    org.eclipse.emf.common.util.BasicEMap.Entry<String, String> entry =
                        (org.eclipse.emf.common.util.BasicEMap.Entry<String, String>) rawEntry;
                    property.getAdditionalProperties().put(entry.getKey(), entry.getValue());
                }
                org.talend.designer.sparkjoblet.model.sparkJobletProperties.SparkJobletProcessItem item =
                    org.talend.designer.sparkjoblet.model.sparkJobletProperties.SparkJobletPropertiesFactory.eINSTANCE
                        .createSparkJobletProcessItem();
                org.talend.designer.joblet.model.JobletProcess copiedProcess =
                    (org.talend.designer.joblet.model.JobletProcess)
                        org.eclipse.emf.ecore.util.EcoreUtil.copy(sparkSource.getJobletProcess());
                String sourceLabel = sourceObject.getLabel();
                if (sourceLabel != null && !sourceLabel.isEmpty()) {
                    for (Object rawNode : copiedProcess.getNode()) {
                        NodeType node = (NodeType) rawNode;
                        for (Object rawParameter : node.getElementParameter()) {
                            ElementParameterType parameter = (ElementParameterType) rawParameter;
                            String value = parameter.getValue();
                            if (value != null && value.contains(sourceLabel)) {
                                parameter.setValue(value.replace(sourceLabel, label));
                            }
                        }
                        for (Object rawMetadata : node.getMetadata()) {
                            org.talend.designer.core.model.utils.emf.talendfile.MetadataType metadata =
                                (org.talend.designer.core.model.utils.emf.talendfile.MetadataType) rawMetadata;
                            String name = metadata.getName();
                            if (name != null && name.contains(sourceLabel)) {
                                metadata.setName(name.replace(sourceLabel, label));
                            }
                        }
                    }
                    for (Object rawConnection : copiedProcess.getConnection()) {
                        org.talend.designer.core.model.utils.emf.talendfile.ConnectionType connection =
                            (org.talend.designer.core.model.utils.emf.talendfile.ConnectionType) rawConnection;
                        if (connection.getLabel() != null) {
                            connection.setLabel(connection.getLabel().replace(sourceLabel, label));
                        }
                        if (connection.getMetaname() != null) {
                            connection.setMetaname(connection.getMetaname().replace(sourceLabel, label));
                        }
                    }
                }
                item.setJobletProcess(copiedProcess);
                property.setItem(item);
                item.setProperty(property);
                org.eclipse.core.runtime.Path targetPath = new org.eclipse.core.runtime.Path("");
                Throwable failure = null;
                for (int attempt = 0; attempt < 3 && failure == null; attempt++) {
                    try {
                        factory.create(item, targetPath);
                        failure = null;
                        break;
                    } catch (Throwable problem) {
                        failure = problem;
                        pause(700);
                    }
                }
                if (failure != null) {
                    return "{\"ok\":false,\"error\":" + quote("create failed: " + failure) + "}";
                }
                if (item.eResource() == null) {
                    return "{\"ok\":false,\"id\":" + quote(property.getId())
                        + ",\"error\":\"create returned a detached item (eResource is null); save skipped\"}";
                }
                failure = null;
                for (int attempt = 0; attempt < 3 && failure == null; attempt++) {
                    try {
                        factory.save(item, true);
                        failure = null;
                        break;
                    } catch (Throwable problem) {
                        failure = problem;
                        pause(700);
                    }
                }
                if (failure != null) {
                    String identity = "unknown";
                    String repositoryBefore = "unknown";
                    boolean deleted = false;
                    String deleteError = null;
                    IRepositoryViewObject found = null;
                    try {
                        found = findObjectById(property.getId());
                        repositoryBefore = found == null ? "absent" : "present";
                    } catch (Throwable notFound) {
                        repositoryBefore = "unknown";
                    }
                    if (found != null) {
                        if (found.getProperty() == null || found.getProperty().getItem() == null) {
                            identity = "unknown";
                        } else if (property.getId().equals(found.getId())) {
                            identity = "own-by-id";
                        } else {
                            identity = "foreign";
                        }
                    }
                    if ("own-by-id".equals(identity)) {
                        try {
                            ProxyRepositoryFactory.getInstance().deleteObjectPhysical(found);
                            deleted = true;
                        } catch (Throwable cleanupProblem) {
                            deleteError = String.valueOf(cleanupProblem);
                        }
                    }
                    return "{\"ok\":false,\"id\":" + quote(property.getId())
                        + ",\"error\":" + quote("save failed: " + failure)
                        + ",\"cleanup\":{\"identity\":" + quote(identity)
                        + ",\"repositoryBefore\":" + quote(repositoryBefore)
                        + ",\"item\":\"unknown\",\"properties\":\"unknown\""
                        + ",\"deleted\":" + deleted
                        + (deleteError == null ? "" : ",\"deleteError\":" + quote(deleteError))
                        + "}}";
                }
                IRepositoryViewObject persisted = findObjectById(property.getId());
                Item persistedItem = persisted.getProperty().getItem();
                int nodes = persistedItem instanceof org.talend.designer.sparkjoblet.model.sparkJobletProperties.SparkJobletProcessItem p
                    ? p.getJobletProcess().getNode().size() : -1;
                String file = null;
                try {
                    Object resource = persistedItem.eResource();
                    file = resource instanceof org.eclipse.emf.ecore.resource.Resource r && r.getURI() != null
                        ? r.getURI().toFileString() : null;
                } catch (RuntimeException ignored) {
                }
                return "{\"ok\":true,\"id\":" + quote(property.getId())
                    + ",\"label\":" + quote(persisted.getLabel())
                    + ",\"version\":" + quote(persisted.getVersion())
                    + ",\"nodes\":" + nodes
                    + ",\"file\":" + quote(file) + "}";
            });
        }
    }

    private static String createJoblet(String arg) throws Exception {
        String[] parts = arg.split("\\s+");
        if (parts.length < 1 || parts[0].isEmpty()) {
            return "{\"ok\":false,\"error\":\"createJoblet needs <label> [spark|joblet] [folder]\"}";
        }
        String label = parts[0];
        String kind = parts.length > 1 ? parts[1] : "spark";
        String folder = parts.length > 2 ? parts[2] : "";
        if (!label.matches("[A-Za-z0-9_.-]+")) {
            return "{\"ok\":false,\"error\":\"unsafe label: " + label + "\"}";
        }
        return ui(() -> {
            ProxyRepositoryFactory factory = ProxyRepositoryFactory.getInstance();
            org.talend.core.model.properties.Property property =
                org.talend.core.model.properties.PropertiesFactory.eINSTANCE.createProperty();
            property.setId(java.util.UUID.randomUUID().toString());
            property.setLabel(label);
            property.setDisplayName(label);
            property.setVersion("0.1");
            property.setStatusCode("DEFAULT");
            org.talend.core.model.properties.Item item;
            org.talend.designer.joblet.model.JobletProcess process =
                org.talend.designer.joblet.model.JobletFactory.eINSTANCE.createJobletProcess();
            boolean standardKind = "joblet".equalsIgnoreCase(kind) || "standard".equalsIgnoreCase(kind);
            if (standardKind) {
                org.talend.core.model.properties.JobletProcessItem joblet =
                    org.talend.core.model.properties.PropertiesFactory.eINSTANCE.createJobletProcessItem();
                joblet.setJobletProcess(process);
                item = joblet;
            } else {
                org.talend.designer.sparkjoblet.model.sparkJobletProperties.SparkJobletProcessItem spark =
                    org.talend.designer.sparkjoblet.model.sparkJobletProperties.SparkJobletPropertiesFactory.eINSTANCE
                        .createSparkJobletProcessItem();
                spark.setJobletProcess(process);
                item = spark;
            }
            property.setItem(item);
            item.setProperty(property);
            org.eclipse.core.runtime.Path targetPath = new org.eclipse.core.runtime.Path(folder);
            Throwable failure = null;
            for (int attempt = 0; attempt < 3 && failure == null; attempt++) {
                try {
                    factory.create(item, targetPath);
                    failure = null;
                    break;
                } catch (Throwable problem) {
                    failure = problem;
                    try {
                        findObjectById(property.getId());
                        failure = null;
                        break;
                    } catch (Exception notCreated) {
                        pause(700);
                    }
                }
            }
            if (failure != null) {
                throw new IllegalStateException("create failed: " + failure);
            }
            failure = null;
            for (int attempt = 0; attempt < 3 && failure == null; attempt++) {
                try {
                    factory.save(item, true);
                    failure = null;
                    break;
                } catch (Throwable problem) {
                    failure = problem;
                    pause(700);
                }
            }
            if (failure != null) {
                return "{\"ok\":false,\"id\":" + quote(property.getId())
                    + ",\"label\":" + quote(property.getLabel())
                    + ",\"error\":" + quote("save failed: " + failure) + "}";
            }
            return "{\"ok\":true,\"id\":" + quote(property.getId())
                + ",\"label\":" + quote(property.getLabel())
                + ",\"version\":" + quote(property.getVersion())
                + ",\"type\":" + quote(item.getClass().getSimpleName())
                + ",\"folder\":" + quote(folder) + "}";
        });
    }

    private static String jobletNodes(String wanted) throws Exception {
        return ui(() -> {
            IRepositoryViewObject object = findObject(wanted);
            Item item = object.getProperty().getItem();
            if (!(item instanceof org.talend.core.model.properties.JobletProcessItem joblet)) {
                return "{\"ok\":false,\"error\":\"not a joblet: " + item.getClass().getSimpleName() + "\"}";
            }
            org.talend.designer.joblet.model.JobletProcess process = joblet.getJobletProcess();
            List<String> nodes = new ArrayList<>();
            for (Object raw : process.getNode()) {
                NodeType node = (NodeType) raw;
                List<String> params = new ArrayList<>();
                for (Object parameter : node.getElementParameter()) {
                    ElementParameterType value = (ElementParameterType) parameter;
                    String text = value.getValue();
                    if (text != null && text.length() > 40) {
                        text = text.substring(0, 40) + "...";
                    }
                    params.add(value.getName() + "=" + text);
                }
                String unique = null;
                for (Object parameter : node.getElementParameter()) {
                    ElementParameterType value = (ElementParameterType) parameter;
                    if ("UNIQUE_NAME".equals(value.getName())) {
                        unique = value.getValue();
                        break;
                    }
                }
                nodes.add("{\"name\":" + quote(node.getComponentName())
                    + ",\"unique\":" + quote(unique)
                    + ",\"params\":[" + String.join(",", params.stream().map(McpActivator::quote).toList()) + "]}");
            }
            return "{\"ok\":true,\"label\":" + quote(object.getLabel())
                + ",\"nodes\":[" + String.join(",", nodes) + "]}";
        });
    }


    private static String rebindJoblet(String arg) throws Exception {
        String[] parts = arg.split("\\s+");
        if (parts.length < 3) {
            return "{\"ok\":false,\"error\":\"rebindJoblet needs <parent> <oldLabel> <newLabel>\"}";
        }
        synchronized (WRITE_LOCK) {
            return ui(() -> {
                IRepositoryViewObject parentObject = findObject(parts[0]);
                Item parentItem = parentObject.getProperty().getItem();
                if (!(parentItem instanceof ProcessItem processItem) || processItem.getProcess() == null) {
                    return "{\"ok\":false,\"error\":\"parent is not a job\"}";
                }
                IRepositoryViewObject targetObject = findObject(parts[2]);
                String newLabel = targetObject.getProperty().getLabel();
                String newVersion = targetObject.getVersion();
                int rebound = 0;
                for (Object raw : processItem.getProcess().getNode()) {
                    org.talend.designer.core.model.utils.emf.talendfile.NodeType node =
                        (org.talend.designer.core.model.utils.emf.talendfile.NodeType) raw;
                    if (!parts[1].equals(node.getComponentName())) {
                        continue;
                    }
                    String oldUnique = uniqueName(node);
                    String newUnique = newLabel + "_1";
                    for (int suffix = 2; uniqueTaken(processItem.getProcess(), newUnique); suffix++) {
                        newUnique = newLabel + "_" + suffix;
                    }
                    node.setComponentName(newLabel);
                    node.setComponentVersion(newVersion);
                    for (Object rawParameter : node.getElementParameter()) {
                        org.talend.designer.core.model.utils.emf.talendfile.ElementParameterType parameter =
                            (org.talend.designer.core.model.utils.emf.talendfile.ElementParameterType) rawParameter;
                        if ("LABEL".equals(parameter.getName())) {
                            parameter.setValue(newLabel);
                        }
                        if ("PROCESS_TYPE_VERSION".equals(parameter.getName())) {
                            parameter.setValue("Latest");
                        }
                    }
                    setParameter(node, "UNIQUE_NAME", newUnique);
                    for (Object rawMetadata : node.getMetadata()) {
                        org.talend.designer.core.model.utils.emf.talendfile.MetadataType metadata =
                            (org.talend.designer.core.model.utils.emf.talendfile.MetadataType) rawMetadata;
                        if (oldUnique != null && oldUnique.equals(metadata.getName())) {
                            metadata.setName(newUnique);
                        }
                    }
                    if (oldUnique != null) {
                        for (Object rawConnection : processItem.getProcess().getConnection()) {
                            org.talend.designer.core.model.utils.emf.talendfile.ConnectionType connection =
                                (org.talend.designer.core.model.utils.emf.talendfile.ConnectionType) rawConnection;
                            if (oldUnique.equals(connection.getSource())) {
                                connection.setSource(newUnique);
                            }
                            if (oldUnique.equals(connection.getTarget())) {
                                connection.setTarget(newUnique);
                            }
                        }
                    }
                    rebound++;
                }
                if (rebound == 0) {
                    return "{\"ok\":false,\"error\":\"no reference to " + parts[1] + " in the parent\"}";
                }
                ProxyRepositoryFactory.getInstance().save(parentItem, true);
                return "{\"ok\":true,\"parent\":" + quote(parentObject.getLabel())
                    + ",\"replaced\":" + quote(parts[1])
                    + ",\"with\":" + quote(newLabel)
                    + ",\"version\":" + quote(newVersion)
                    + ",\"nodes\":" + rebound + "}";
            });
        }
    }

    private static String copyItem(String arg) throws Exception {
        String[] parts = arg.split("\\s+");
        if (parts.length < 2) {
            return "{\"ok\":false,\"error\":\"copyItem needs <source> <newLabel>\"}";
        }
        String source = parts[0];
        String label = parts[1];
        if (!label.matches("[A-Za-z0-9_.-]+")) {
            return "{\"ok\":false,\"error\":\"unsafe label: " + label + "\"}";
        }
        return ui(() -> {
            ProxyRepositoryFactory factory = ProxyRepositoryFactory.getInstance();
            IRepositoryViewObject object = findObject(source);
            Item item = object.getProperty().getItem();
            IPath path = new org.eclipse.core.runtime.Path("");
            Item clone = factory.copy(item, path);
            clone.getProperty().setLabel(label);
            clone.getProperty().setDisplayName(label);
            clone.getProperty().setAuthor(item.getProperty().getAuthor());
            factory.save(clone);
            return "{\"ok\":true,\"source\":" + quote(object.getLabel())
                + ",\"id\":" + quote(clone.getProperty().getId())
                + ",\"label\":" + quote(clone.getProperty().getLabel())
                + ",\"version\":" + quote(clone.getProperty().getVersion())
                + ",\"type\":" + quote(clone.getClass().getSimpleName()) + "}";
        });
    }

    private static String deleteItem(String wanted) throws Exception {
        if (wanted.isEmpty()) {
            return "{\"ok\":false,\"error\":\"deleteItem needs a label\"}";
        }
        synchronized (WRITE_LOCK) {
        return ui(() -> {
            IRepositoryViewObject object = findObject(wanted);
            if (isOpen(object.getId())) {
                return "{\"ok\":false,\"error\":\"editor is open; close it first\"}";
            }
            ProxyRepositoryFactory.getInstance().deleteObjectPhysical(object);
            return "{\"ok\":true,\"deleted\":" + quote(object.getLabel()) + "}";
        });
    }

        }
    private static String quoteList(List<String> values) {
        List<String> quoted = new ArrayList<>();
        for (String value : values) {
            quoted.add(quote(value));
        }
        return "[" + String.join(",", quoted) + "]";
    }

    private static final Object WRITE_LOCK = new Object();
    private static final Map<String, String> FILL_RECEIPTS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String, Object> BUILD_LOCKS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Set<String> BUILDING = java.util.concurrent.ConcurrentHashMap.newKeySet();

    static String createJobGraph(String payload) {
        try {
            var plan = CreateJobGraph.parse(payload);
            return withGraphWriteGate(plan.dryRun(), () -> CreateJobGraph.create(plan));
        } catch (Exception | LinkageError failure) {
            return "{\"ok\":false,\"applied\":false,\"error\":" + quote(String.valueOf(failure)) + "}";
        }
    }

    private static String editJobGraph(String payload) {
        try {
            var request = EditJobGraph.parse(payload);
            return withGraphWriteGate(request.dryRun(), () -> editJobGraph(request));
        } catch (Exception | LinkageError failure) {
            return "{\"ok\":false,\"applied\":false,\"error\":" + quote(String.valueOf(failure)) + "}";
        }
    }

    private static String withGraphWriteGate(boolean dryRun, Callable<String> run) throws Exception {
        synchronized (WRITE_LOCK) {
            if (!dryRun) writeInProgress = true;
            try {
                return ui(run);
            } catch (LinkageError failure) {
                // An escaping UI/runtime linkage failure does not prove a confirmed write was never reached.
                return "{\"ok\":false,\"dryRun\":" + dryRun + ",\"applied\":" + (dryRun ? "false" : "\"unknown\"")
                    + ",\"error\":" + quote(String.valueOf(failure)) + "}";
            } finally {
                if (!dryRun) writeInProgress = false;
            }
        }
    }

    private static String editJobGraph(EditJobGraph.Request request) throws Exception {
        Project project = ProjectManager.getInstance().getCurrentProject();
        if (project == null || !request.project().equals(project.getTechnicalLabel())) {
            throw new IllegalStateException("requested project is not current in Studio");
        }
        ProxyRepositoryFactory factory = ProxyRepositoryFactory.getInstance();
        if (request.sparkBatch()) {
            return new SparkBatchSave(factory, McpActivator::currentProject, McpActivator::isOpen, SparkBatchGraph::plan)
                .edit(project, request);
        }
        IRepositoryViewObject object = factory.getLastVersion(project, request.id());
        if (object == null || !request.id().equals(object.getId()) || object.isDeleted()) {
            throw new IllegalStateException("active Job not found by exact ID in current project");
        }
        Item item = object.getProperty().getItem();
        var owner = factory.getProject(item);
        if (owner == null || !project.getTechnicalLabel().equals(owner.getTechnicalLabel())) {
            throw new IllegalStateException("Job does not belong to the current project");
        }
        graphEditTarget(item, request);
        if (isOpen(object.getId())) {
            throw new IllegalStateException("editor is open; close it first");
        }
        var status = factory.getStatus(item);
        if (status == null || (!status.isEditable() && !status.isPotentiallyEditable())) {
            throw new IllegalStateException("Job is not editable in the repository");
        }
        String before = pinnedGraphRevision(item, request);
        var changes = planGraphEdit(item, request);
        if (request.structural() && !before.equals(modelRevision(item))) {
            throw new IllegalStateException("Spark Joblet revision changed during structural planning");
        }
        String identity = ",\"id\":" + quote(object.getId()) + ",\"label\":" + quote(object.getLabel())
            + ",\"version\":" + quote(object.getVersion()) + ",\"type\":" + quote(item.getClass().getSimpleName());
        String diffs = ",\"changes\":[" + String.join(",", changes.diffs) + "]";
        if (request.dryRun()) {
            return "{\"ok\":true,\"dryRun\":true,\"applied\":false,\"revision\":" + quote(before) + identity + diffs + "}";
        }
        String confirmation = ",\"dryRun\":false,\"previousRevision\":" + quote(before) + identity + diffs;
        if (changes.empty()) {
            return "{\"ok\":true,\"applied\":false,\"revision\":" + quote(before) + confirmation + "}";
        }
        // Never borrow a lock acquired by an editor or another operation, even under the same user.
        if (!status.isPotentiallyEditable()) {
            throw new IllegalStateException("cannot acquire an exclusive repository lock for this Job");
        }
        String version = object.getVersion();
        String label = object.getLabel();
        var repositoryContext = factory.getRepositoryContext();
        var lockAttempt = GraphLockAttempt.capture(item,
            repositoryContext == null ? null : repositoryContext.getUser(), System.currentTimeMillis());
        if (request.structural() && lockAttempt == null) {
            throw new IllegalStateException("cannot prove the Spark Joblet repository lock is clear");
        }
        String lockFailure = acquireGraphLock(() -> factory.lock(item),
            () -> releasePartialGraphLock(factory, project, request.id(), version, label, lockAttempt, System.currentTimeMillis()),
            request.structural());
        if (lockFailure != null) return lockFailure;

        Item locked = item;
        Map<String, byte[]> snapshot = null;
        EditJobGraph.Changes staged = null;
        var attempt = new GraphSaveAttempt();
        boolean released;
        String after = null;
        String failure = null;
        String rollback = "notNeeded";
        GraphRecovery rollbackFailure = null;
        GraphRecovery releaseFailure = null;
        try {
            Item current = lockedGraphJob(factory, project, request.id(), version, label);
            if (isOpen(request.id()) || !item.eClass().equals(current.eClass()) || !before.equals(modelRevision(current))
                    || request.structural() && current != item) {
                throw new IllegalStateException("Job changed while acquiring the repository lock");
            }
            locked = current;
            staged = planGraphEdit(locked, request);
            if (request.structural()
                    && (isOpen(request.id()) || !before.equals(modelRevision(locked))
                    || lockedGraphJob(factory, project, request.id(), version, label) != locked)) {
                throw new IllegalStateException("Spark Joblet changed during locked structural planning");
            }
            // Snapshot only after rechecking the live identity/revision under our lock. The
            // properties snapshot intentionally includes that lock for any on-disk recovery.
            snapshot = snapshotItem(locked);
            if (snapshot == null) throw new IllegalStateException("cannot snapshot the locked Job resources");

            var lockedItem = locked;
            after = attempt.write(locked, staged, before, edited -> {
                if (isOpen(request.id()) || lockedGraphJob(factory, project, request.id(), version, label) != lockedItem) {
                    throw new IllegalStateException("native graph or repository identity changed before save");
                }
                attempt.saveAttempted = true;
                factory.save(project, edited, true);
            });
        } catch (Exception | LinkageError problem) {
            failure = String.valueOf(problem);
            // Before a save attempt, undo only our in-memory changes. Never rewrite the files.
            if (attempt.mutationStarted) {
                boolean restored;
                if (request.structural()) {
                    rollbackFailure = attempt.saveAttempted
                        ? restoreStructuralGraph(factory, project, locked, request.id(), version, label, snapshot, before)
                        : revertStructuralGraph(locked, staged, before);
                    restored = rollbackFailure == null;
                } else {
                    restored = attempt.saveAttempted
                        ? restoreGraphJob(factory, project, locked, request.id(), version, label, snapshot, before)
                        : revertGraphModel(locked, staged, before);
                }
                rollback = restored ? "restored" : "unverified";
            }
        } finally {
            if (request.structural()) {
                releaseFailure = releaseStructuralGraphLock(factory, project, locked, request.id(), version, label,
                    attempt.saveAttempted && "restored".equals(rollback));
                released = releaseFailure == null;
            } else {
                released = releaseGraphLock(factory, project, locked, request.id(), version, label);
            }
        }
        String recoveryFailures = graphRecoveryField("rollbackFailure", rollbackFailure)
            + graphRecoveryField("lockReleaseFailure", releaseFailure);
        if (failure != null) {
            return "{\"ok\":false,\"applied\":" + ("unverified".equals(rollback) ? "\"unknown\"" : "false")
                + ",\"rollback\":" + quote(rollback) + ",\"lockRelease\":" + quote(released ? "verified" : "unverified")
                + (request.structural() ? ",\"stage\":" + quote(attempt.stage()) : "")
                + ",\"error\":" + quote(failure) + recoveryFailures + confirmation + "}";
        }
        if (!released) {
            return "{\"ok\":false,\"applied\":true,\"revision\":" + quote(after) + confirmation
                + (request.structural() ? ",\"lockRelease\":\"unverified\"" + recoveryFailures : "")
                + ",\"error\":\"graph saved but repository lock release could not be verified\"}";
        }
        return "{\"ok\":true,\"applied\":true,\"revision\":" + quote(after) + confirmation + "}";
    }

    static ProcessType graphEditTarget(Item item, EditJobGraph.Request request) {
        ProcessType process = graphProcess(item);
        if (process == null || process.eIsProxy()) throw new IllegalStateException("target has no loaded graph design");
        if (request.structural()) {
            if (!(item instanceof SparkJobletProcessItem)
                    || !emptyOr(process.getFramework(), "Spark") || !emptyOr(process.getJobType(), "Big_Data_Batch")) {
                throw new IllegalStateException("structural edits require a Spark Batch Joblet");
            }
        } else {
            String type = item.eClass().getName();
            if (!("MapReduceProcessItem".equals(type) && "Spark".equals(process.getFramework())
                    && "Big_Data_Batch".equals(process.getJobType()))
                    && !("ProcessItem".equals(type) && emptyOr(process.getFramework(), "")
                    && emptyOr(process.getJobType(), "Standard"))) {
                throw new IllegalStateException("only Standard and Spark Batch Jobs support the original graph operations");
            }
        }
        return process;
    }

    private static boolean emptyOr(String value, String expected) {
        return value == null || value.isEmpty() || expected.equals(value);
    }

    private static ProcessType graphProcess(Item item) {
        return item instanceof SparkJobletProcessItem joblet ? joblet.getJobletProcess()
            : item instanceof ProcessItem job ? job.getProcess() : null;
    }

    static String pinnedGraphRevision(Item item, EditJobGraph.Request request) {
        String revision = modelRevision(item);
        if (revision == null || (request.expectedRevision() != null && !request.expectedRevision().equals(revision))) {
            throw new IllegalStateException("revision missing or changed; refresh the graph and preview again");
        }
        return revision;
    }

    private static EditJobGraph.Changes planGraphEdit(Item item, EditJobGraph.Request request) throws Exception {
        var process = graphEditTarget(item, request);
        if (!request.structural()) {
            return EditJobGraph.plan(process, request, "Spark".equals(process.getFramework()));
        }
        var target = (JobletProcess) process;
        var branch = SparkJobletGraph.plan(target, request);
        return branch.stage(target, CreateJobGraph.sparkBranch(branch.nodes(), branch.links()));
    }

    static final class GraphSaveAttempt {
        private boolean mutationStarted;
        private boolean saveAttempted;
        private String stage = "prepareLockedGraph";

        String stage() { return stage; }

        String write(Item item, EditJobGraph.Changes staged, String before, ApplyItemSave save) throws Exception {
            var joblet = item instanceof SparkJobletProcessItem spark ? spark : null;
            JobletProcess expected = null;
            if (joblet != null) {
                // A repository lock/getLastVersion can leave the live design cached while the file changed.
                stage = "verifyBaseline";
                try {
                    verifySavedSparkJoblet(joblet, joblet.getJobletProcess());
                } catch (Exception problem) {
                    throw new IllegalStateException("persisted Spark Joblet differs from the pinned live design before apply", problem);
                }
                // Compare against the original plus the detached additions, not against post-mutation live state.
                stage = "captureExpected";
                expected = staged.expectedJoblet(joblet.getJobletProcess());
            }
            stage = "mutate";
            mutationStarted = true;
            staged.apply();
            if (!staged.matches() || joblet != null && !sameJobletDesign(expected, joblet.getJobletProcess())) {
                throw new IllegalStateException("native graph changed before save");
            }
            stage = "save";
            save.save(item);
            stage = "verifyLive";
            if (!staged.matches()) {
                throw new IllegalStateException("edited graph could not be verified after save");
            }
            if (joblet != null) {
                if (!sameJobletDesign(expected, joblet.getJobletProcess())) {
                    throw new IllegalStateException("native save changed the live Spark Joblet design");
                }
                stage = "verifyPersisted";
                verifySavedSparkJoblet(joblet, expected);
            }
            String revision = modelRevision(item);
            if (revision == null || revision.equals(before)) {
                throw new IllegalStateException("edited graph revision could not be verified after save");
            }
            return revision;
        }
    }

    private static Item lockedGraphJob(ProxyRepositoryFactory factory, Project project,
            String id, String version, String label) throws Exception {
        Item item = graphJob(factory, project, id, version, label);
        if (!"LOCK_BY_USER".equals(factory.getStatus(item).name())) {
            throw new IllegalStateException("exclusive repository lock could not be verified");
        }
        return item;
    }

    private static Item graphJob(ProxyRepositoryFactory factory, Project project,
            String id, String version, String label) throws Exception {
        if (!project.getTechnicalLabel().equals(currentProject())) {
            throw new IllegalStateException("edit project changed while holding the repository lock");
        }
        IRepositoryViewObject current = factory.getLastVersion(project, id);
        if (current == null || current.isDeleted() || !id.equals(current.getId())
            || !version.equals(current.getVersion()) || !label.equals(current.getLabel())) {
            throw new IllegalStateException("Job identity changed while holding the repository lock");
        }
        Item item = current.getProperty().getItem();
        if (!(item instanceof ProcessItem || item instanceof SparkJobletProcessItem)) {
            throw new IllegalStateException("graph target type changed while holding the repository lock");
        }
        var owner = factory.getProject(item);
        if (owner == null || !project.getTechnicalLabel().equals(owner.getTechnicalLabel())) {
            throw new IllegalStateException("Job no longer belongs to the edit project");
        }
        return item;
    }

    private static boolean revertGraphModel(Item item, EditJobGraph.Changes changes, String before) {
        try {
            changes.revert();
            return before.equals(modelRevision(item));
        } catch (Exception | LinkageError failure) {
            return false;
        }
    }

    private static boolean restoreGraphJob(ProxyRepositoryFactory factory, Project project, Item item,
            String id, String version, String label, Map<String, byte[]> snapshot, String before) {
        try {
            if (lockedGraphJob(factory, project, id, version, label) != item
                || !restoreFiles(snapshot) || !reloadModel(item)) return false;
            // Reload replaces the EObjects. Verify the re-resolved Job, not the pre-reload instance.
            return before.equals(modelRevision(lockedGraphJob(factory, project, id, version, label)));
        } catch (Exception | LinkageError failure) {
            return false;
        }
    }

    private record GraphRecovery(String stage, String reason) {}

    private static String graphRecoveryField(String key, GraphRecovery failure) {
        return failure == null ? "" : "," + quote(key) + ":{\"stage\":" + quote(failure.stage)
            + ",\"reason\":" + quote(failure.reason) + "}";
    }

    private static GraphRecovery revertStructuralGraph(Item item, EditJobGraph.Changes staged, String before) {
        String stage = "revertModel";
        try {
            staged.revert();
            stage = "verifyRevertedRevision";
            return before.equals(modelRevision(item)) ? null : new GraphRecovery(stage, "original revision does not match");
        } catch (Exception | LinkageError failure) {
            return new GraphRecovery(stage, failure.getClass().getSimpleName());
        }
    }

    private static GraphRecovery restoreStructuralGraph(ProxyRepositoryFactory factory, Project project, Item item,
            String id, String version, String label, Map<String, byte[]> snapshot, String before) {
        String stage = "verifyRollbackOwnership";
        try {
            if (lockedGraphJob(factory, project, id, version, label) != item || isOpen(id)) {
                return new GraphRecovery(stage, "locked target changed or its editor opened");
            }
            String failedStage = rollbackApplyItem(item, snapshot);
            if (failedStage != null) {
                return new GraphRecovery(failedStage, switch (failedStage) {
                    case "restoreFiles" -> "could not restore the graph resources";
                    case "reloadModel" -> "could not reload the restored design and properties cleanly";
                    default -> "restored resources do not match their snapshots";
                });
            }
            stage = "verifyRestoredRevision";
            return before.equals(modelRevision(lockedGraphJob(factory, project, id, version, label)))
                ? null : new GraphRecovery(stage, "original revision does not match");
        } catch (Exception | LinkageError failure) {
            return new GraphRecovery(stage, failure.getClass().getSimpleName());
        }
    }

    private static GraphRecovery releaseStructuralGraphLock(ProxyRepositoryFactory factory, Project project, Item item,
            String id, String version, String label, boolean restoredAndReloaded) {
        String stage = "resolveLockedTarget";
        try {
            Item current = lockedGraphJob(factory, project, id, version, label);
            if (!item.eClass().equals(current.eClass()) || current != item && !restoredAndReloaded) {
                return new GraphRecovery(stage, "locked target identity changed");
            }
            stage = "unlock";
            factory.unlock(current);
            stage = "verifyUnlock";
            String status = factory.getStatus(graphJob(factory, project, id, version, label)).name();
            return releasedGraphStatus(status) ? null : new GraphRecovery(stage, "repository has not confirmed lock release");
        } catch (Exception | LinkageError failure) {
            return new GraphRecovery(stage, failure.getClass().getSimpleName());
        }
    }

    static String acquireGraphLock(Callable<Boolean> acquire, BooleanSupplier releasePartial, boolean structural) {
        try {
            if (acquire.call()) return null;
            // A normal refusal did not mutate the lock. A fresh same-user stamp may be a competitor's.
            return "{\"ok\":false,\"applied\":false,\"error\":\"could not acquire the repository lock\"}";
        } catch (Exception | LinkageError failure) {
            boolean cleaned = releasePartial.getAsBoolean();
            return "{\"ok\":false,\"applied\":false,\"lockRelease\":" + quote(cleaned ? "verified" : "unverified")
                + graphRecoveryField("lockReleaseFailure", !structural || cleaned ? null
                    : new GraphRecovery("releasePartialLock", "could not verify lock cleanup after acquisition failed"))
                + ",\"error\":" + quote(String.valueOf(failure)) + "}";
        }
    }

    // LocalRepositoryFactory can set all three lock fields before its properties save throws.
    // Only the same live item/state, originally clear and stamped by this user during our call,
    // is enough to authorize cleanup. A replaced/cached-differently item is not proof of ownership.
    record GraphLockAttempt(Item item, ItemState state, User user, long since) {
        static GraphLockAttempt capture(Item item, User user, long since) {
            ItemState state = item.getState();
            return user != null && clear(state) ? new GraphLockAttempt(item, state, user, since) : null;
        }

        boolean ownsPartialLock(Item current, long until) {
            if (current != item || current.getState() != state || !state.isLocked() || state.getLocker() != user) {
                return false;
            }
            var date = state.getLockDate();
            return date != null && date.getTime() >= since && date.getTime() <= until;
        }

        boolean cleared(Item current) {
            return current == item && current.getState() == state && clear(state);
        }

        private static boolean clear(ItemState state) {
            return state != null && !state.isLocked() && state.getLocker() == null && state.getLockDate() == null;
        }
    }

    private static boolean releasePartialGraphLock(ProxyRepositoryFactory factory, Project project,
            String id, String version, String label, GraphLockAttempt attempt, long until) {
        if (attempt == null) return false;
        try {
            Item current = graphJob(factory, project, id, version, label);
            var context = factory.getRepositoryContext();
            if (context == null || context.getUser() != attempt.user()
                || !attempt.ownsPartialLock(current, until) || !"LOCK_BY_USER".equals(factory.getStatus(current).name())) {
                return false;
            }
            factory.unlock(current);
            return attempt.cleared(graphJob(factory, project, id, version, label));
        } catch (Exception | LinkageError failure) {
            return false;
        }
    }

    private static boolean releaseGraphLock(ProxyRepositoryFactory factory, Project project, Item item,
            String id, String version, String label) {
        try {
            item = lockedGraphJob(factory, project, id, version, label);
        } catch (Exception | LinkageError ignored) {
            // Still attempt native unlock of the object we acquired, but never a replacement item.
        }
        try {
            factory.unlock(item);
            String status = factory.getStatus(graphJob(factory, project, id, version, label)).name();
            return releasedGraphStatus(status);
        } catch (Exception | LinkageError failure) {
            return false;
        }
    }

    private static boolean releasedGraphStatus(String status) {
        return "DEFAULT".equals(status) || "EDITABLE".equals(status) || "LOCK_BY_OTHER".equals(status) || "NEW".equals(status);
    }

    private static Object buildLock(String label, String version) {
        return BUILD_LOCKS.computeIfAbsent(label + "_" + version, key -> new Object());
    }
    private static volatile boolean writeInProgress;

    private static String apply(String payload) throws Exception {
        Map<String, Object> plan = Json.map(Json.parse(payload));
        boolean dryRun = !Boolean.FALSE.equals(plan.get("dryRun"));
        boolean confirm = Boolean.TRUE.equals(plan.get("confirm"));
        if (!dryRun && !confirm) {
            return "{\"ok\":false,\"error\":\"write refused: pass dryRun=false and confirm=true explicitly\"}";
        }
        if (dryRun) {
            return runPlan(plan, true);
        }
        synchronized (WRITE_LOCK) {
            writeInProgress = true;
            try {
                return ui(() -> runPlan(plan, false));
            } finally {
                writeInProgress = false;
            }
        }
    }

    private static String runPlan(Map<String, Object> plan, boolean dryRun) throws Exception {
        return runPlan(plan, dryRun, McpActivator::findObject, McpActivator::isOpen,
            item -> ProxyRepositoryFactory.getInstance().save(item, true));
    }

    @FunctionalInterface
    interface ApplyItemLookup {
        IRepositoryViewObject find(String ref) throws Exception;
    }

    @FunctionalInterface
    interface ApplyItemSave {
        void save(Item item) throws Exception;
    }

    static String runPlan(Map<String, Object> plan, boolean dryRun, ApplyItemLookup lookup,
            Predicate<String> editorOpen, ApplyItemSave save) throws Exception {
        List<Object> entries = Json.list(plan.get("items"));
        List<PlanItem> planned = new ArrayList<>();
        for (Object raw : entries) {
            Map<String, Object> entry = Json.map(raw);
            String ref = Json.str(entry.get("item"));
            if (ref == null || ref.isEmpty()) {
                throw new IllegalArgumentException("item is required in every plan entry");
            }
            IRepositoryViewObject object = lookup.find(ref);
            String expected = Json.str(entry.get("expectedVersion"));
            if (expected != null && !expected.isEmpty() && !expected.equals(object.getVersion())) {
                throw new IllegalStateException("version mismatch for " + object.getLabel()
                    + ": expected " + expected + ", actual " + object.getVersion());
            }
            if (editorOpen.test(object.getId())) {
                throw new IllegalStateException("editor is open for " + object.getLabel() + "; close it first");
            }
            Item item = object.getProperty().getItem();
            String expectedRevision = Json.str(entry.get("expectedRevision"));
            if (expectedRevision != null && !expectedRevision.isEmpty()) {
                String actualRevision = modelRevision(item);
                if (!expectedRevision.equals(actualRevision)) {
                    throw new IllegalStateException("revision mismatch for " + object.getLabel()
                        + ": expected " + expectedRevision + ", actual " + actualRevision);
                }
            }
            PlanItem plannedItem = new PlanItem();
            plannedItem.object = object;
            plannedItem.item = item;
            if (item instanceof SparkJobletProcessItem joblet) {
                plannedItem.process = joblet.getJobletProcess();
            } else if (item instanceof ProcessItem job) {
                plannedItem.process = job.getProcess();
            } else {
                throw new IllegalArgumentException("unsupported item type for apply: " + object.getLabel());
            }
            if (plannedItem.process == null || plannedItem.process.eIsProxy()) {
                throw new IllegalStateException("process design is not loaded for " + object.getLabel());
            }
            plannedItem.ops = new ArrayList<>();
            for (Object opRaw : Json.list(entry.get("ops"))) {
                plannedItem.ops.add(parseOp(plannedItem.process, Json.map(opRaw)));
            }
            planned.add(plannedItem);
        }

        List<String> diffs = new ArrayList<>();
        for (PlanItem plannedItem : planned) {
            for (Op op : plannedItem.ops) {
                diffs.add(op.diff(plannedItem.object.getLabel()));
            }
        }
        if (dryRun) {
            return "{\"ok\":true,\"dryRun\":true,\"changes\":[" + String.join(",", diffs) + "]}";
        }

        List<String> saved = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<Map<String, byte[]>> snapshots = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (PlanItem plannedItem : planned) {
            labels.add(plannedItem.object.getLabel());
        }
        for (PlanItem plannedItem : planned) {
            if (plannedItem.ops.isEmpty()) {
                skipped.add(quote(labels.get(snapshots.size())));
                snapshots.add(null);
                continue;
            }
            Map<String, byte[]> snapshot = snapshotItem(plannedItem.item);
            if (snapshot == null) {
                return "{\"ok\":false,\"error\":" + quote("cannot snapshot "
                    + plannedItem.object.getLabel()
                    + " (.item/.properties are not resolvable files); refusing to write")
                    + ",\"changes\":[" + String.join(",", diffs) + "]}";
            }
            snapshots.add(snapshot);
        }

        for (int index = 0; index < planned.size(); index++) {
            PlanItem plannedItem = planned.get(index);
            if (plannedItem.ops.isEmpty()) {
                continue;
            }
            String stage = "editorCheck";
            try {
                if (editorOpen.test(plannedItem.object.getId())) {
                    throw new IllegalStateException("editor opened for "
                        + plannedItem.object.getLabel() + " during the write; aborting");
                }
                stage = "mutate";
                for (Op op : plannedItem.ops) {
                    mutate(plannedItem.process, op);
                }
                stage = "captureExpected";
                var joblet = plannedItem.item instanceof SparkJobletProcessItem spark ? spark : null;
                JobletProcess expected = joblet == null ? null : EcoreUtil.copy(joblet.getJobletProcess());
                stage = "save";
                save.save(plannedItem.item);
                if (joblet != null) {
                    stage = "verifyLive";
                    if (!sameJobletDesign(expected, joblet.getJobletProcess())) {
                        throw new IllegalStateException("native save changed the live Spark Joblet design");
                    }
                    stage = "verifyPersisted";
                    verifySavedSparkJoblet(joblet, expected);
                }
                saved.add(quote(labels.get(index)));
            } catch (Throwable problem) {
                List<String> restored = new ArrayList<>();
                List<String> restoreFailed = new ArrayList<>();
                List<String> rollbackFailures = new ArrayList<>();
                int lastTouched = "editorCheck".equals(stage) ? index - 1 : index;
                for (int restore = 0; restore <= lastTouched; restore++) {
                    Map<String, byte[]> snapshot = snapshots.get(restore);
                    if (snapshot == null) {
                        continue;
                    }
                    String label = labels.get(restore);
                    String rollbackStage = rollbackApplyItem(planned.get(restore).item, snapshot);
                    if (rollbackStage == null) {
                        restored.add(label);
                    } else {
                        restoreFailed.add(label);
                        rollbackFailures.add("{\"item\":" + quote(label) + ",\"stage\":" + quote(rollbackStage) + "}");
                    }
                }
                String outcome = restoreFailed.isEmpty() ? ",\"saved\":[]"
                    : ",\"applied\":\"unknown\",\"potentiallyChanged\":" + quoteList(restoreFailed)
                        + ",\"rollbackFailures\":[" + String.join(",", rollbackFailures) + "]";
                return "{\"ok\":false" + outcome
                    + ",\"rolledBack\":" + quoteList(restored)
                    + ",\"rollbackFailed\":" + quoteList(restoreFailed)
                    + ",\"skipped\":[" + String.join(",", skipped) + "]"
                    + ",\"failed\":" + quote(labels.get(index))
                    + ",\"stage\":" + quote(stage)
                    + ",\"error\":" + quote(String.valueOf(problem))
                    + ",\"changes\":[" + String.join(",", diffs) + "]}";
            }
        }
        return "{\"ok\":true,\"dryRun\":false,\"saved\":[" + String.join(",", saved)
            + "],\"skipped\":[" + String.join(",", skipped) + "]"
            + ",\"changes\":[" + String.join(",", diffs) + "]}";
    }

    private static String rollbackApplyItem(Item item, Map<String, byte[]> snapshot) {
        String stage = "restoreFiles";
        try {
            boolean restored = restoreFiles(snapshot);
            if (restored) stage = "reloadModel";
            boolean reloaded = reloadModel(item, true);
            if (!restored || !reloaded) return stage;
            stage = "verifyFiles";
            for (var entry : snapshot.entrySet()) {
                if (!Arrays.equals(entry.getValue(), Files.readAllBytes(Path.of(entry.getKey())))) return stage;
            }
            return null;
        } catch (Throwable failure) {
            return stage;
        }
    }

    private static boolean sameJobletDesign(JobletProcess expected, JobletProcess actual) {
        return new EcoreUtil.EqualityHelper() {
            @Override
            protected boolean haveEqualFeature(EObject left, EObject right, EStructuralFeature feature) {
                // Native Spark Joblet save clears the legacy preview and stores screenshots separately.
                return feature == TalendFilePackage.Literals.PROCESS_TYPE__SCREENSHOT
                    || feature == TalendFilePackage.Literals.PROCESS_TYPE__SCREENSHOTS
                    || super.haveEqualFeature(left, right, feature);
            }
        }.equals(expected, actual);
    }

    private static void verifySavedSparkJoblet(SparkJobletProcessItem item, JobletProcess expected) throws Exception {
        Resource design = designResource(item);
        File file = fileOf(design);
        if (file == null || design.getResourceSet() == null) {
            throw new IllegalStateException("cannot read back the saved Spark Joblet design");
        }
        // Use the native resource factory, but a separate resource set, not Studio's cached model.
        var resources = new ResourceSetImpl();
        resources.setResourceFactoryRegistry(design.getResourceSet().getResourceFactoryRegistry());
        resources.setPackageRegistry(design.getResourceSet().getPackageRegistry());
        Resource persisted = resources.createResource(design.getURI());
        if (persisted == null) {
            throw new IllegalStateException("no native resource factory for the saved Spark Joblet design");
        }
        try (var input = Files.newInputStream(file.toPath())) {
            persisted.load(input, Collections.emptyMap());
        }
        var root = EcoreUtil.getObjectByType(persisted.getContents(), expected.eClass());
        if (!persisted.getErrors().isEmpty() || !(root instanceof JobletProcess process)
                || !sameJobletDesign(expected, process)) {
            throw new IllegalStateException("saved Spark Joblet design did not match the expected design on readback");
        }
    }

    static Resource designResource(Item item) {
        if (item == null) {
            return null;
        }
        Resource props = item.eResource();
        for (EStructuralFeature feature : item.eClass().getEAllStructuralFeatures()) {
            String name = feature.getName();
            if (!"process".equals(name) && !"jobletProcess".equals(name)) {
                continue;
            }
            Object value;
            try {
                value = item.eGet(feature);
            } catch (Exception ignored) {
                continue;
            }
            if (!(value instanceof EObject design)) {
                continue;
            }
            EObject resolved = design;
            if (props != null && props.getResourceSet() != null) {
                try {
                    resolved = EcoreUtil.resolve(design, props.getResourceSet());
                } catch (Exception ignored) {
                    resolved = design;
                }
            }
            if (resolved.eResource() != null) {
                return resolved.eResource();
            }
        }
        return null;
    }

    private static String dump(String wanted) throws Exception {
        if (wanted.isEmpty()) {
            return "{\"ok\":false,\"error\":\"dump needs an item label or id\"}";
        }
        return ui(() -> {
            IRepositoryViewObject object = findObject(wanted);
            Item item = object.getProperty().getItem();
            Resource resource = designResource(item);
            if (resource == null) {
                resource = item.eResource();
            }
            if (resource == null) {
                return "{\"ok\":false,\"error\":\"item resource is not loaded\"}";
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            resource.save(out, Collections.emptyMap());
            String xml = out.toString(StandardCharsets.UTF_8);
            return "{\"ok\":true,\"id\":" + quote(object.getId())
                + ",\"label\":" + quote(object.getLabel())
                + ",\"version\":" + quote(object.getVersion())
                + ",\"type\":" + quote(item.getClass().getSimpleName())
                + (item instanceof MapReduceProcessItem ? ",\"sparkJavaFlags\":true,\"sparkJavaCode\":true" : "")
                + ",\"revision\":" + quote(sha256Hex(xml))
                + ",\"xml\":" + quote(xml) + "}";
        });
    }

    private static boolean isOpen(String id) {
        for (IWorkbenchWindow window : PlatformUI.getWorkbench().getWorkbenchWindows()) {
            for (IWorkbenchPage page : window.getPages()) {
                for (IEditorReference reference : page.getEditorReferences()) {
                    try {
                        IEditorInput input = reference.getEditorInput();
                        if (input instanceof IRepositoryEditorInput repositoryInput
                            && id.equals(repositoryInput.getId())) {
                            return true;
                        }
                    } catch (Throwable ignored) {
                        // Cannot prove the editor is closed; treat it as open.
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isDirty(String id) {
        for (IWorkbenchWindow window : PlatformUI.getWorkbench().getWorkbenchWindows()) {
            for (IWorkbenchPage page : window.getPages()) {
                for (IEditorReference reference : page.getEditorReferences()) {
                    if (!reference.isDirty()) {
                        continue;
                    }
                    try {
                        IEditorInput input = reference.getEditorInput();
                        if (input instanceof IRepositoryEditorInput repositoryInput
                            && id.equals(repositoryInput.getId())) {
                            return true;
                        }
                    } catch (Exception ignored) {
                        // An editor that fails to resolve cannot be dirty for us.
                    }
                }
            }
        }
        return false;
    }

    private static String dirty(String wanted) throws Exception {
        if (wanted.isEmpty()) {
            return "{\"ok\":false,\"error\":\"dirty needs an item label or id\"}";
        }
        return ui(() -> {
            IRepositoryViewObject object = findObject(wanted);
            boolean dirty = isDirty(object.getId());
            return "{\"ok\":true,\"id\":" + quote(object.getId())
                + ",\"label\":" + quote(object.getLabel())
                + ",\"dirty\":" + dirty + "}";
        });
    }


    private static String diagComponents(String names) throws Exception {
        return ui(() -> {
            try {
                org.talend.core.model.components.IComponentsFactory f =
                    org.talend.core.ui.component.ComponentsFactoryProvider.getInstance();
                StringBuilder sb = new StringBuilder("{");
                sb.append("\"size\":").append(f.size());
                sb.append(",\"initializing\":").append(f.isInitializing());
                sb.append(",\"product\":").append(quote(String.valueOf(
                    org.eclipse.core.runtime.Platform.getProduct() == null
                        ? null : org.eclipse.core.runtime.Platform.getProduct().getId())));
                String ptype = null;
                try {
                    ptype = org.talend.repository.ProjectManager.getInstance()
                        .getCurrentProject().getEmfProject().getType();
                } catch (RuntimeException ignored) {
                }
                sb.append(",\"projectType\":").append(quote(String.valueOf(ptype)));
                java.util.Map<String, java.util.Map<String, java.util.Set<
                    org.talend.core.model.components.IComponent>>> families = f.getComponentNameMap();
                sb.append(",\"families\":{");
                boolean firstFamily = true;
                for (java.util.Map.Entry<String, java.util.Map<String, java.util.Set<
                    org.talend.core.model.components.IComponent>>> entry : families.entrySet()) {
                    if (!firstFamily) {
                        sb.append(',');
                    }
                    sb.append(quote(entry.getKey())).append(':').append(entry.getValue().size());
                    firstFamily = false;
                }
                sb.append('}');
                sb.append(",\"probe\":{");
                boolean firstProbe = true;
                String[] probes = names.isEmpty()
                    ? new String[] {"tJDBCInput"}
                    : names.split(",");
                for (String name : probes) {
                    if (!firstProbe) {
                        sb.append(',');
                    }
                    String key = name.trim();
                    sb.append(quote(key)).append(":{");
                    for (String family : new String[] {"DI", "SPARK", "MR", "BIG_DATA"}) {
                        sb.append(quote(family)).append(':').append(f.get(key, family) != null).append(',');
                    }
                    sb.append("\"any\":").append(f.get(key) != null);
                    sb.append('}');
                    firstProbe = false;
                }
                sb.append('}');
                sb.append('}');
                return sb.toString();
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":" + quote(String.valueOf(e)) + "}";
            }
        });
    }

    private static String poms(String request) throws Exception {
        String[] parts = request.split("\\s+");
        String wanted = parts.length > 0 ? parts[0] : "";
        String contextName = parts.length > 1 ? parts[1] : null;
        if (wanted.isEmpty()) {
            return "{\"ok\":false,\"error\":\"poms needs an item label or id\"}";
        }
        return ui(() -> {
            IRepositoryViewObject object = findObject(wanted);
            Item item = object.getProperty().getItem();
            if (!(item instanceof ProcessItem processItem)) {
                return "{\"ok\":false,\"error\":" + quote("unsupported item type: " + item.eClass().getName()) + "}";
            }
            String pomsKey = object.getLabel() + "_" + object.getVersion();
            if (!BUILDING.add(pomsKey)) {
                return "{\"ok\":false,\"error\":\"a build or poms run is already active for this item\"}";
            }
            try {
            long started = System.currentTimeMillis();
            String revisionBefore = modelRevision(item);
            Exception[] failure = new Exception[1];
            PlatformUI.getWorkbench().getProgressService().run(true, true, monitor -> {
                try {
                    ProcessorUtilities.generateCode(processItem, contextName, false, false, false, monitor);
                } catch (Exception problem) {
                    failure[0] = problem;
                }
            });
            String revisionAfter = modelRevision(item);
            if (failure[0] != null) {
                throw failure[0];
            }
            File pom = findPom(object.getLabel(), object.getVersion());
            return "{\"ok\":true,\"item\":" + quote(object.getLabel())
                + ",\"version\":" + quote(object.getVersion())
                + ",\"durationMs\":" + (System.currentTimeMillis() - started)
                + ",\"revisionBefore\":" + quote(revisionBefore)
                + ",\"revisionAfter\":" + quote(revisionAfter)
                + ",\"modelChanged\":" + (revisionBefore == null || revisionAfter == null
                    ? "null" : Boolean.toString(!revisionBefore.equals(revisionAfter)))
                + ",\"pom\":" + quote(pom == null ? null : pom.getAbsolutePath()) + "}";
            } finally {
                BUILDING.remove(pomsKey);
            }
        });
    }

    private static void deleteJavaNamed(File dir, String name) {
        if (dir == null || !dir.isDirectory()) {
            return;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (child.isDirectory()) {
                deleteJavaNamed(child, name);
            } else if (child.getName().equals(name) && !child.delete()) {
                throw new IllegalStateException("cannot remove stale generated source: " + child);
            }
        }
    }

    private static File findPomFor(IRepositoryViewObject object, String projectName) {
        if (projectName == null) {
            return null;
        }
        String wanted = (object.getLabel() + "_" + object.getVersion()).toLowerCase(Locale.ROOT);
        for (IProject project : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
            if (!projectName.equals(project.getName())) {
                continue;
            }
            IFolder jobs = project.getFolder("poms").getFolder("jobs");
            if (jobs.getLocation() == null) {
                continue;
            }
            File dir = findDirNamed(jobs.getLocation().toFile(), wanted, 0);
            if (dir != null) {
                return new File(dir, "pom.xml");
            }
        }
        return null;
    }

    private static IRepositoryViewObject pinnedBuildTarget(String projectName, String id) throws Exception {
        Project current = ProjectManager.getInstance().getCurrentProject();
        if (current == null || !projectName.equals(current.getTechnicalLabel())) {
            throw new IllegalStateException("build project is no longer current in Studio");
        }
        ProxyRepositoryFactory factory = ProxyRepositoryFactory.getInstance();
        IRepositoryViewObject target = factory.getLastVersion(current, id);
        if (target == null || !id.equals(target.getId()) || target.isDeleted()
            || !(target.getProperty().getItem() instanceof ProcessItem processItem)) {
            throw new IllegalStateException("build Job not found by exact ID in pinned project");
        }
        var owner = factory.getProject(processItem);
        if (owner == null || !projectName.equals(owner.getTechnicalLabel())
            || !ProjectManager.getInstance().isInCurrentMainProject(processItem)) {
            throw new IllegalStateException("build Job does not belong to pinned project");
        }
        return target;
    }

    private static File findPom(String label, String version) {
        String wanted = (label + "_" + version).toLowerCase(Locale.ROOT);
        for (IProject project : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
            IFolder jobs = project.getFolder("poms").getFolder("jobs");
            if (jobs.getLocation() == null) {
                continue;
            }
            File dir = findDirNamed(jobs.getLocation().toFile(), wanted, 0);
            if (dir != null) {
                return new File(dir, "pom.xml");
            }
        }
        return null;
    }

    private static String build(String request, boolean projectPinned) throws Exception {
        String[] parts = request.split("\\s+");
        String wanted = parts.length > 0 ? parts[0] : "";
        String contextName = null;
        String source = "editor";
        String expectedRevision = null;
        String expectedProject = null;
        List<String> pins = new ArrayList<>();
        for (int i = 1; i < parts.length; i++) {
            String token = parts[i];
            if (token.startsWith("rev=")) {
                if (expectedRevision != null || !token.substring(4).matches("[0-9a-f]{64}")) {
                    return "{\"ok\":false,\"reason\":\"invalid rev= pin\"}";
                }
                expectedRevision = token.substring(4);
            } else if (token.startsWith("project=")) {
                if (!projectPinned || expectedProject != null || !token.substring(8).matches("[A-Za-z][A-Za-z0-9_]{0,62}")) {
                    return "{\"ok\":false,\"reason\":\"invalid project= pin\"}";
                }
                expectedProject = token.substring(8);
            } else if (token.startsWith("pins=")) {
                for (String pin : token.substring(5).split(",", -1)) {
                    int colon = pin.indexOf(':');
                    if (colon <= 0
                        || !pin.substring(0, colon).matches("[A-Za-z0-9_.-]+")
                        || !pin.substring(colon + 1).matches("[0-9a-f]{64}")) {
                        return "{\"ok\":false,\"reason\":\"invalid pins= entry\"}";
                    }
                    pins.add(pin);
                }
            } else if ("saved".equals(token) || "editor".equals(token)) {
                source = token;
            } else if (contextName == null && !token.isEmpty()) {
                contextName = token;
            }
        }
        if (wanted.isEmpty()) {
            return "{\"ok\":false,\"error\":\"build needs an item label or id\"}";
        }
        if (projectPinned && (expectedProject == null || expectedRevision == null || !wanted.matches("[A-Za-z0-9_-]{1,128}"))) {
            return "{\"ok\":false,\"reason\":\"project-pinned builds need a project, exact item ID and revision\"}";
        }
        final String projectPin = expectedProject;
        final boolean savedBuild = "saved".equals(source);
        IRepositoryViewObject object = ui(() -> projectPin == null ? findObject(wanted) : pinnedBuildTarget(projectPin, wanted));
        if ("saved".equals(source) && ui(() -> isDirty(object.getId()))) {
            return "{\"ok\":false,\"error\":\"editor has unsaved changes; save it or use source=editor\"}";
        }
        Item item = object.getProperty().getItem();
        if (!(item instanceof ProcessItem)) {
            return "{\"ok\":false,\"error\":" + quote("unsupported item type: " + item.eClass().getName()) + "}";
        }
        final String buildKey = object.getLabel() + "_" + object.getVersion();
        Object buildMonitor = buildLock(object.getLabel(), object.getVersion());
        synchronized (buildMonitor) {
        if (!BUILDING.add(buildKey)) {
            return "{\"ok\":false,\"reason\":\"poms or another build is active for this item\"}";
        }
        try {
        synchronized (WRITE_LOCK) {
        final ProcessItem processItem = (ProcessItem) item;
        final String pinnedRevision = expectedRevision;
        final List<String> pinnedItems = pins;
        final String generationContext = contextName;
        final File stalePom = findPomFor(object, projectPin == null ? currentProject() : projectPin);
        long generationStart = System.currentTimeMillis();
        String generated = ui(() -> {
            try {
                ProcessItem target = processItem;
                if (projectPin != null) {
                    IRepositoryViewObject current = pinnedBuildTarget(projectPin, wanted);
                    if (!object.getVersion().equals(current.getVersion()) || !object.getLabel().equals(current.getLabel())) {
                        return "build Job identity changed since validation";
                    }
                    if (savedBuild && isDirty(current.getId())) return "editor has unsaved changes";
                    target = (ProcessItem) current.getProperty().getItem();
                }
                if (pinnedRevision != null && !pinnedRevision.equals(modelRevision(target))) {
                    return "the parent model changed since validation";
                }
                for (String pin : pinnedItems) {
                    int colon = pin.indexOf(':');
                    String pinnedId = pin.substring(0, colon);
                    String pinnedRevisionValue = pin.substring(colon + 1);
                    Item pinnedItem = findObjectById(pinnedId).getProperty().getItem();
                    if (!pinnedRevisionValue.equals(modelRevision(pinnedItem))) {
                        return "item " + pinnedId + " changed since it was validated";
                    }
                }
                if (stalePom != null) {
                    deleteJavaNamed(new File(stalePom.getParentFile(), "src/main/java"),
                        target.getProperty().getLabel() + ".java");
                }
                final ProcessItem generationItem = target;
                PlatformUI.getWorkbench().getProgressService().run(true, true, monitor -> {
                    try {
                        if (projectPin != null && !projectPin.equals(currentProject())) {
                            throw new IllegalStateException("build project changed before generation");
                        }
                        ProcessorUtilities.generateCode(generationItem, generationContext, false, false, false, monitor);
                    } catch (Exception problem) {
                        throw new java.lang.reflect.InvocationTargetException(problem);
                    }
                });
                return null;
            } catch (Throwable problem) {
                Throwable cause = problem instanceof java.lang.reflect.InvocationTargetException
                    && problem.getCause() != null ? problem.getCause() : problem;
                return String.valueOf(cause);
            }
        });
        if (generated != null) {
            return "{\"ok\":false,\"built\":" + quote(object.getLabel())
                + ",\"reason\":" + quote(generated) + "}";
        }
        File pom = findPomFor(object, projectPin == null ? currentProject() : projectPin);
        if (pom == null) {
            return "{\"ok\":false,\"built\":" + quote(object.getLabel())
                + ",\"reason\":\"no Maven POM for this item's project after code generation\"}";
        }
        File jobDir = pom.getParentFile();
        long buildStart = System.currentTimeMillis();
        String label = object.getLabel();

        File javaSource = awaitSource(jobDir, label, 20);
        boolean sourceReady = javaSource != null && javaSource.length() > 0
            && javaSource.lastModified() >= generationStart;
        if (!sourceReady) {
            return "{\"ok\":false,\"built\":" + quote(label)
                + ",\"reason\":\"no freshly generated java source\""+"}";
        }

        String[] maven = runMaven(jobDir, pom);
        List<String> emptySources = emptyJavaSources(new File(jobDir, "target"));
        int sourceCount = countSources(new File(jobDir, "src/main/java"));

        File zip = newestArchive(jobDir, ".zip");
        File jar = newestArchive(jobDir, ".jar");
        Artifact verified = verifyArtifact(zip, label, object.getVersion(), buildStart);
        File artifactFile = zip;
        if (!verified.compiled) {
            Artifact fromJar = verifyJar(jar, label, object.getVersion(), buildStart);
            if (fromJar.compiled || !verified.packaged) {
                verified = fromJar;
                artifactFile = jar;
            }
        }
        String reason = null;
        if (!verified.compiled) {
            if (!sourceReady) {
                reason = "Talend generated no usable .java source for this job (empty or missing)";
            } else if (maven[1].contains("BUILD FAILURE")) {
                reason = "Maven failed; see log";
            } else if (verified.classes == 0) {
                reason = "job jar contains no class files";
            } else {
                reason = "entry class " + label + ".class is missing from the job jar";
            }
        }
        List<String> emptyQuoted = new ArrayList<>();
        for (String name : emptySources) {
            emptyQuoted.add(quote(name));
        }
        boolean mavenOk = "0".equals(maven[0]);
        return "{\"ok\":" + (verified.packaged && verified.compiled && mavenOk && sourceReady)
            + ",\"built\":" + quote(label)
            + ",\"version\":" + quote(object.getVersion())
            + ",\"packaged\":" + verified.packaged
            + ",\"compiled\":" + verified.compiled
            + ",\"classes\":" + verified.classes
            + ",\"jar\":" + quote(verified.jar)
            + ",\"entry\":" + quote(verified.entry)
            + ",\"entryTime\":" + verified.entryTime
            + ",\"sources\":" + sourceCount
            + ",\"sourceFile\":" + quote(javaSource == null ? null : javaSource.getAbsolutePath())
            + ",\"sourceBytes\":" + (javaSource == null ? 0 : javaSource.length())
            + ",\"emptySources\":[" + String.join(",", emptyQuoted) + "]"
            + ",\"reason\":" + quote(reason)
            + ",\"mavenExit\":" + maven[0]
            + ",\"target\":" + quote(artifactFile == null ? null : artifactFile.getAbsolutePath())
            + ",\"bytes\":" + (artifactFile == null ? 0 : artifactFile.length())
            + ",\"log\":" + quote(tail(maven[1], 6000)) + "}";
        }
        } finally {
            BUILDING.remove(buildKey);
        }
        }
    }

    @FunctionalInterface
    interface SparkEditorInputFactory {
        IEditorInput create(MapReduceProcessItem item) throws Exception;
    }

    static IEditorPart openGuiEditor(IRepositoryViewObject object, IWorkbenchPage page,
            SparkEditorInputFactory sparkInput) throws Exception {
        var property = object.getProperty();
        if (!(property.getItem() instanceof MapReduceProcessItem item)
                || !"Spark".equals(property.getAdditionalProperties().get("FRAMEWORK"))) {
            return openEditor(object, page);
        }

        String editorId = "org.talend.designer.mapreduce.editor";
        String itemId = object.getId();
        String version = object.getVersion();
        boolean otherVersionOpen = false;
        // A new native input loads the process and may acquire a repository lock.
        for (IEditorReference reference : page.getEditorReferences()) {
            if (!editorId.equals(reference.getId())) {
                continue;
            }
            if (reference.getEditorInput() instanceof IRepositoryEditorInput existing && itemId.equals(existing.getId())) {
                if (!version.equals(existing.getVersion())) {
                    otherVersionOpen = true;
                    continue;
                }
                IEditorPart editor = verifiedSparkEditor(reference.getEditor(true), itemId, version);
                page.activate(editor);
                return editor;
            }
        }
        if (otherVersionOpen) {
            throw new IllegalStateException("A different version of Spark Batch item is already open: " + itemId);
        }
        IEditorPart editor = page.openEditor(sparkInput.create(item), editorId, true,
            IWorkbenchPage.MATCH_INPUT | IWorkbenchPage.MATCH_ID);
        return verifiedSparkEditor(editor, itemId, version);
    }

    private static IEditorPart verifiedSparkEditor(IEditorPart editor, String itemId, String version) {
        if (!(editor instanceof IMultiPageTalendEditor)
                || !(editor.getEditorInput() instanceof IRepositoryEditorInput input)
                || !itemId.equals(input.getId()) || !version.equals(input.getVersion())) {
            throw new IllegalStateException("Spark Batch editor did not open for " + itemId + " version " + version);
        }
        return editor;
    }

    private static IEditorPart openEditor(IRepositoryViewObject object) throws Exception {
        return openEditor(object, PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage());
    }

    private static IEditorPart openEditor(IRepositoryViewObject object, IWorkbenchPage page) throws Exception {
        Item item = object.getProperty().getItem();
        String editorId;
        IEditorInput input;
        if (item instanceof SparkJobletProcessItem sparkJoblet) {
            editorId = "org.talend.designer.sparkjoblet.ui.editors.SparkJobletMultiPageTalendEditor";
            org.osgi.framework.Bundle bundle = Platform.getBundle("org.talend.designer.sparkjoblet");
            if (bundle == null) {
                throw new IllegalStateException("bundle org.talend.designer.sparkjoblet is not available");
            }
            Class<?> inputClass = bundle.loadClass(
                "org.talend.designer.sparkjoblet.ui.editors.SparkJobletEditorInput");
            Object created = inputClass
                .getConstructor(JobletProcessItem.class, boolean.class, Boolean.class, Boolean.class, Boolean.class)
                .newInstance(sparkJoblet, true, null, Boolean.TRUE, Boolean.FALSE);
            input = (IEditorInput) created;
        } else if (item instanceof JobletProcessItem jobletItem) {
            editorId = "org.talend.designer.joblet.multieditor";
            input = new JobletEditorInput(jobletItem, true, null, Boolean.TRUE);
        } else if (item instanceof ProcessItem processItem) {
            editorId = "org.talend.designer.core.ui.MultiPageTalendEditor";
            input = new ProcessEditorInput(processItem, true, null, Boolean.TRUE);
        } else {
            throw new IllegalStateException("unsupported item type: " + item.eClass().getName());
        }
        for (IEditorReference reference : page.getEditorReferences()) {
            try {
                if (!editorId.equals(reference.getId())) {
                    continue;
                }
                IEditorInput existing = reference.getEditorInput();
                if (existing instanceof IRepositoryEditorInput repositoryInput
                    && object.getId().equals(repositoryInput.getId())) {
                    return page.openEditor(existing, editorId, true,
                        IWorkbenchPage.MATCH_INPUT | IWorkbenchPage.MATCH_ID);
                }
            } catch (Exception ignored) {
                // A broken reference cannot be reused.
            }
        }
        return page.openEditor(input, editorId, true,
            IWorkbenchPage.MATCH_INPUT | IWorkbenchPage.MATCH_ID);
    }

    private static File awaitSource(File jobDir, String label, int rounds) throws InterruptedException {
        File previous = null;
        long previousLength = -1;
        for (int i = 0; i < rounds; i++) {
            File current = findSource(jobDir, label);
            long length = current == null ? -1 : current.length();
            if (length > 0 && previous != null && length == previousLength
                && previous.getAbsolutePath().equals(current.getAbsolutePath())) {
                return current;
            }
            previous = current;
            previousLength = length;
            Thread.sleep(2000);
        }
        return previous;
    }

    private static File findSource(File jobDir, String label) {
        return findNamed(new File(jobDir, "src/main/java"), label + ".java", 0);
    }

    private static File findNamed(File dir, String name, int depth) {
        if (depth > 12) {
            return null;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return null;
        }
        for (File child : children) {
            if (child.isDirectory()) {
                File deeper = findNamed(child, name, depth + 1);
                if (deeper != null) {
                    return deeper;
                }
            } else if (child.getName().equals(name)) {
                return child;
            }
        }
        return null;
    }

    private static int countSources(File dir) {
        int total = 0;
        File[] children = dir.listFiles();
        if (children == null) {
            return 0;
        }
        for (File child : children) {
            total += child.isDirectory() ? countSources(child) : (child.getName().endsWith(".java") ? 1 : 0);
        }
        return total;
    }

    private static File newestArchive(File jobDir, String extension) {
        File target = new File(jobDir, "target");
        File[] files = target.listFiles((dir, name) -> name.endsWith(extension));
        if (files == null || files.length == 0) {
            return null;
        }
        File best = files[0];
        for (File candidate : files) {
            if (candidate.lastModified() > best.lastModified()) {
                best = candidate;
            }
        }
        return best;
    }

    private static Artifact verifyJar(File jarFile, String label, String version, long buildStart) {
        Artifact artifact = new Artifact();
        if (jarFile == null || !jarFile.isFile()) {
            return artifact;
        }
        artifact.jar = jarFile.getName();
        artifact.packaged = jarFile.lastModified() >= buildStart;
        try (ZipFile zip = new ZipFile(jarFile)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!name.endsWith(".class")) {
                    continue;
                }
                artifact.classes++;
                String simple = name.substring(name.lastIndexOf('/') + 1, name.length() - 6);
                long time = entry.getTime();
                if (simple.equalsIgnoreCase(label) && (time <= 0 || time >= buildStart - 5000)) {
                    artifact.compiled = true;
                    artifact.entry = name;
                    artifact.entryTime = time;
                }
            }
        } catch (Exception ignored) {
            return artifact;
        }
        return artifact;
    }

    private static String tail(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(text.length() - max);
    }

    private static String[] runMaven(File jobDir, File pom) throws Exception {
        String studio = System.getProperty("talend.mcp.studio", "/Applications/TalendStudio-8/studio");
        String maven = System.getProperty("talend.mcp.mvn", "/opt/homebrew/bin/mvn");
        if (!new File(maven).isFile()) {
            maven = "mvn";
        }
        File javaHome = new File(System.getProperty("java.home"));
        File settings = new File(studio, "configuration/maven_user_settings.xml");
        File license = new File(studio, "license");
        ProcessBuilder builder = new ProcessBuilder(
            maven, "-B", "-o",
            "-s", settings.getAbsolutePath(),
            "package",
            "-f", pom.getAbsolutePath(),
            "-Dlicense.path=" + license.getAbsolutePath(),
            "-Dsigner.disabled=true",
            "-DskipTests");
        builder.directory(jobDir);
        builder.redirectErrorStream(true);
        builder.environment().put("JAVA_HOME", javaHome.getAbsolutePath());
        builder.environment().put("PATH", javaHome.getAbsolutePath() + "/bin:" + System.getenv("PATH"));
        java.lang.Process process = builder.start();
        byte[] output = process.getInputStream().readAllBytes();
        int code = process.waitFor();
        String text = new String(output, StandardCharsets.UTF_8);
        return new String[] { Integer.toString(code), text };
    }

    private static String login(String wanted) throws Exception {
        return ui(() -> {
            LoginHelper helper = LoginHelper.getInstance();
            if (wanted.isEmpty()) {
                boolean ok = helper.loginAuto();
                return "{\"ok\":" + ok + ",\"auto\":true,\"current\":" + quote(currentProject()) + "}";
            }
            ConnectionBean connection = helper.getCurrentSelectedConnBean();
            if (connection == null) {
                List<ConnectionBean> saved = helper.loadSavedConnections();
                connection = saved.isEmpty() ? null : saved.get(0);
            }
            if (connection == null) {
                return "{\"ok\":false,\"error\":\"no saved connection\"}";
            }
            Project[] projects = helper.getProjects(connection);
            Project project = helper.getProjectByName(projects, wanted);
            if (project == null) {
                return "{\"ok\":false,\"error\":" + quote("project not found: " + wanted) + "}";
            }
            boolean ok = helper.logIn(connection, project);
            return "{\"ok\":" + ok + ",\"project\":" + quote(project.getTechnicalLabel())
                + ",\"current\":" + quote(currentProject()) + "}";
        });
    }

    private static String currentProject() {
        Project project = ProjectManager.getInstance().getCurrentProject();
        return project == null ? null : project.getTechnicalLabel();
    }

    private static String items() throws Exception {
        List<String> entries = ui(() -> {
            List<String> rows = new ArrayList<>();
            ProxyRepositoryFactory factory = ProxyRepositoryFactory.getInstance();
            for (ERepositoryObjectType type : repositoryTypes()) {
                List<IRepositoryViewObject> objects;
                try {
                    objects = factory.getAll(type);
                } catch (Exception problem) {
                    continue;
                }
                for (IRepositoryViewObject object : objects) {
                    rows.add("{\"id\":" + quote(object.getId())
                        + ",\"label\":" + quote(object.getLabel())
                        + ",\"version\":" + quote(object.getVersion())
                        + ",\"path\":" + quote(object.getPath())
                        + ",\"type\":" + quote(String.valueOf(type))
                        + ",\"status\":" + quote(String.valueOf(object.getRepositoryStatus()))
                        + "}");
                }
            }
            return rows;
        });
        return "{\"ok\":true,\"count\":" + entries.size() + ",\"items\":[" + String.join(",", entries) + "]}";
    }

    private static String projects() throws Exception {
        String current = ui(() -> {
            Project project = ProjectManager.getInstance().getCurrentProject();
            return project == null ? null : project.getTechnicalLabel();
        });
        List<Project> all = ui(() -> {
            ProjectManager manager = ProjectManager.getInstance();
            List<Project> list = new ArrayList<>(manager.getAllReferencedProjects());
            Project project = manager.getCurrentProject();
            if (project != null) {
                list.add(0, project);
            }
            return list;
        });
        Set<String> seen = new LinkedHashSet<>();
        List<String> entries = new ArrayList<>();
        for (Project project : all) {
            String technical = project.getTechnicalLabel();
            if (technical == null || !seen.add(technical)) {
                continue;
            }
            entries.add("{\"technical\":" + quote(technical)
                + ",\"label\":" + quote(project.getLabel())
                + ",\"current\":" + technical.equals(current) + "}");
        }
        return "{\"ok\":true,\"current\":" + quote(current) + ",\"projects\":[" + String.join(",", entries) + "]}";
    }

    private static String product() {
        if (Platform.getProduct() == null) {
            return "";
        }
        return Platform.getProduct().getId();
    }

    private static String workspace() {
        if (Platform.getInstanceLocation() == null || Platform.getInstanceLocation().getURL() == null) {
            return "";
        }
        return Platform.getInstanceLocation().getURL().getPath();
    }

    private static <T> T ui(Callable<T> action) throws Exception {
        Display display = Display.getDefault();
        if (display == null || display.isDisposed() || display.getThread() == Thread.currentThread()) {
            return action.call();
        }
        return ui(display::syncExec, action);
    }

    static <T> T ui(Consumer<Runnable> syncExec, Callable<T> action) throws Exception {
        var task = new FutureTask<>(action);
        syncExec.accept(task);
        try {
            return task.get();
        } catch (ExecutionException failed) {
            // Keep the original error off SWT's event loop and propagate it to the request.
            Throwable cause = failed.getCause();
            if (cause instanceof Exception exception) throw exception;
            if (cause instanceof Error error) throw error;
            throw failed;
        }
    }


    private static final class Artifact {
        boolean packaged;
        boolean compiled;
        int classes;
        String entry;
        String jar;
        long entryTime;
    }

    private static Artifact verifyArtifact(File zipFile, String label, String version, long buildStart) {
        Artifact artifact = new Artifact();
        if (zipFile == null || !zipFile.isFile()) {
            return artifact;
        }
        artifact.packaged = zipFile.length() > 0 && zipFile.lastModified() >= buildStart;
        String suffix = "_" + version.replace('.', '_') + ".jar";
        try (ZipFile zip = new ZipFile(zipFile)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!name.endsWith(".jar")) {
                    continue;
                }
                String base = name.substring(name.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
                if (!base.endsWith(suffix)) {
                    continue;
                }
                artifact.jar = name;
                try (ZipInputStream in = new ZipInputStream(zip.getInputStream(entry))) {
                    ZipEntry nested;
                    while ((nested = in.getNextEntry()) != null) {
                        String nestedName = nested.getName();
                        if (!nestedName.endsWith(".class")) {
                            continue;
                        }
                        artifact.classes++;
                        String simple = nestedName.substring(nestedName.lastIndexOf('/') + 1, nestedName.length() - 6);
                        long time = nested.getTime();
                        boolean fresh = time <= 0 || time >= buildStart - 5000;
                        if (simple.equalsIgnoreCase(label) && fresh) {
                            artifact.compiled = true;
                            artifact.entry = name + "!" + nestedName;
                            artifact.entryTime = time;
                        }
                    }
                }
                break;
            }
        } catch (Exception problem) {
            return artifact;
        }
        return artifact;
    }

    private static List<String> emptyJavaSources(File target) {
        List<String> empty = new ArrayList<>();
        File jobDir = target == null || target.getParentFile() == null ? null : target.getParentFile().getParentFile();
        if (jobDir == null) {
            return empty;
        }
        collectEmptySources(new File(jobDir, "src/main/java"), empty, 0);
        return empty;
    }

    private static void collectEmptySources(File dir, List<String> out, int depth) {
        if (depth > 12) {
            return;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (child.isDirectory()) {
                collectEmptySources(child, out, depth + 1);
            } else if (child.getName().endsWith(".java") && child.length() == 0) {
                out.add(child.getName());
            }
        }
    }

    private static String mavenLog(String label, String version) {
        String wanted = (label + "_" + version).toLowerCase(Locale.ROOT);
        for (IProject project : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
            IFolder jobs = project.getFolder("poms").getFolder("jobs");
            if (jobs.getLocation() == null) {
                continue;
            }
            File dir = jobs.getLocation().toFile();
            if (!dir.isDirectory()) {
                continue;
            }
            File found = findLogDir(dir, wanted, 0);
            if (found != null) {
                return tailOf(new File(found, "lastGenerated.log"), 6000);
            }
        }
        return "";
    }

    private static File findDirNamed(File dir, String wanted, int depth) {
        if (depth > 8) {
            return null;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return null;
        }
        for (File child : children) {
            if (!child.isDirectory()) {
                continue;
            }
            if (child.getName().equalsIgnoreCase(wanted)) {
                return child;
            }
            File deeper = findDirNamed(child, wanted, depth + 1);
            if (deeper != null) {
                return deeper;
            }
        }
        return null;
    }

    private static File findLogDir(File dir, String wanted, int depth) {
        if (depth > 8) {
            return null;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return null;
        }
        for (File child : children) {
            if (!child.isDirectory()) {
                continue;
            }
            if (child.getName().equalsIgnoreCase(wanted) && new File(child, "lastGenerated.log").isFile()) {
                return child;
            }
            File deeper = findLogDir(child, wanted, depth + 1);
            if (deeper != null) {
                return deeper;
            }
        }
        return null;
    }

    private static String tailOf(File file, int max) {
        try {
            if (!file.isFile()) {
                return "";
            }
            byte[] all = Files.readAllBytes(file.toPath());
            int from = Math.max(0, all.length - max);
            return new String(all, from, all.length - from, StandardCharsets.UTF_8);
        } catch (Exception problem) {
            return "";
        }
    }

    static String quote(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder out = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        out.append(String.format("\\u%04x", (int) ch));
                    } else {
                        out.append(ch);
                    }
                }
            }
        }
        return out.append('"').toString();
    }

    private static void log(Path home, String message) {
        try {
            Files.createDirectories(home);
            Files.writeString(home.resolve("bridge.log"), Instant.now() + " " + message + System.lineSeparator(),
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignored) {
            // Diagnostics only; never break the IDE because logging failed.
        }
    }
}
