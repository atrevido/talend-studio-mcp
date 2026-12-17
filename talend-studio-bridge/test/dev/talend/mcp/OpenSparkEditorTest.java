package dev.talend.mcp;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;

import org.eclipse.ui.IEditorInput;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IEditorReference;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.PartInitException;
import org.talend.core.model.properties.PropertiesFactory;
import org.talend.core.model.repository.IRepositoryEditorInput;
import org.talend.core.model.repository.IRepositoryViewObject;
import org.talend.designer.core.IMultiPageTalendEditor;
import org.talend.designer.core.model.utils.emf.talendfile.TalendFileFactory;
import org.talend.designer.mapreduce.mapRedProperties.MapRedPropertiesFactory;
import org.talend.designer.mapreduce.mapRedProperties.MapReduceProcessItem;

/** Real Talend EMF item with an isolated workbench and native input-construction boundary. */
public final class OpenSparkEditorTest {
    private static final String SPARK_EDITOR = "org.talend.designer.mapreduce.editor";
    private static final String STANDARD_EDITOR = "org.talend.designer.core.ui.MultiPageTalendEditor";
    private static final String ID = "_synthetic_spark_batch";
    private static final String VERSION = "0.1";
    private static final String OTHER_VERSION = "0.2";

    private record Job(MapReduceProcessItem item, IRepositoryViewObject view) {}

    public static void main(String[] args) throws Exception {
        Job job = job();
        IEditorInput requested = input(ID, VERSION);
        IEditorPart designer = designer(requested);
        fresh(job, requested, designer, null, true);
        fresh(job, requested, null, new PartInitException("open failed"), false);
        fresh(job, requested, null, null, false);
        fresh(job, requested, designer(input(ID, OTHER_VERSION)), null, false);
        fresh(job, requested, designer(input(ID + "_other", VERSION)), null, false);
        fresh(job, requested,
            stub(IEditorPart.class, (proxy, method, argv) -> requested), null, false);
        reuse(job, VERSION, null);
        reuse(job, VERSION, new IllegalStateException("activation failed"));
        reuse(job, OTHER_VERSION, null);
        System.out.println("PASS: Spark Batch fresh open, exact ID/version reuse, and no retry on failed open/activation");
    }

    private static Job job() {
        var item = MapRedPropertiesFactory.eINSTANCE.createMapReduceProcessItem();
        var process = TalendFileFactory.eINSTANCE.createProcessType();
        process.setFramework("Spark");
        process.setJobType("Big_Data_Batch");
        item.setProcess(process);
        var property = PropertiesFactory.eINSTANCE.createProperty();
        property.setId(ID);
        property.setLabel("SyntheticBatch");
        property.setVersion(VERSION);
        property.getAdditionalProperties().put("FRAMEWORK", "Spark");
        item.setProperty(property);
        var object = stub(IRepositoryViewObject.class, (proxy, method, args) -> switch (method.getName()) {
            case "getId" -> property.getId();
            case "getProperty" -> property;
            case "getVersion" -> property.getVersion();
            default -> throw new AssertionError(method);
        });
        return new Job(item, object);
    }

    private static void fresh(Job job, IEditorInput requested, IEditorPart result, PartInitException failure,
            boolean success) throws Exception {
        var welcome = reference("org.eclipse.ui.internal.introeditor", null, null);
        int[] constructions = {0};
        int[] opens = {0};
        var page = stub(IWorkbenchPage.class, (proxy, method, args) -> switch (method.getName()) {
            case "getEditorReferences" -> new IEditorReference[] {welcome};
            case "openEditor" -> {
                opens[0]++;
                check(args[0] == requested, "must pass the exact newly created input");
                check(SPARK_EDITOR.equals(args[1]), "must use the native MapReduce editor ID");
                check(Boolean.TRUE.equals(args[2]), "must activate the requested editor");
                check(Integer.valueOf(IWorkbenchPage.MATCH_INPUT | IWorkbenchPage.MATCH_ID).equals(args[3]),
                    "must match both input and editor ID");
                if (failure != null) throw failure;
                yield result;
            }
            default -> throw new AssertionError(method);
        });
        try {
            IEditorPart opened = McpActivator.openGuiEditor(job.view(), page, item -> {
                constructions[0]++;
                check(item == job.item(), "must construct from the exact requested EMF item");
                return requested;
            });
            check(success && opened == result, "must return only the requested Spark Batch designer");
        } catch (PartInitException thrown) {
            check(!success && thrown == failure, "must propagate the original workbench exception");
        } catch (IllegalStateException refused) {
            check(!success && failure == null, "only an unverified editor result may be refused: " + refused);
        }
        check(constructions[0] == 1 && opens[0] == 1, "must construct and open exactly once");
    }

    private static void reuse(Job job, String openVersion, IllegalStateException activationFailure) throws Exception {
        IEditorInput existing = input(ID, openVersion);
        IEditorPart editor = designer(existing);
        var references = new IEditorReference[] {
            reference(SPARK_EDITOR, input(ID + "_other", VERSION), null),
            reference(STANDARD_EDITOR, input(ID, VERSION), null),
            reference(SPARK_EDITOR, existing, editor)
        };
        boolean conflict = !VERSION.equals(openVersion);
        int[] activations = {0};
        var page = stub(IWorkbenchPage.class, (proxy, method, args) -> switch (method.getName()) {
            case "getEditorReferences" -> references;
            case "activate" -> {
                activations[0]++;
                check(!conflict && args[0] == editor, "can only activate the exact matching editor");
                if (activationFailure != null) throw activationFailure;
                yield null;
            }
            default -> throw new AssertionError(method);
        });
        try {
            check(McpActivator.openGuiEditor(job.view(), page, item -> {
                throw new AssertionError("must not construct an input for an already open item");
            }) == editor, "must return the exact existing editor");
            check(!conflict && activationFailure == null, "must not report failed or conflicting reuse as success");
        } catch (IllegalStateException thrown) {
            check(conflict || (activationFailure != null && thrown == activationFailure),
                "must propagate the original activation error: " + thrown);
        }
        check(activations[0] == (conflict ? 0 : 1), "must not retry activation or activate a version conflict");
    }

    private static IEditorPart designer(IEditorInput input) {
        return stub(IMultiPageTalendEditor.class, (proxy, method, args) -> switch (method.getName()) {
            case "getEditorInput" -> input;
            default -> throw new AssertionError(method);
        });
    }

    private static IEditorInput input(String id, String version) {
        return IEditorInput.class.cast(Proxy.newProxyInstance(OpenSparkEditorTest.class.getClassLoader(),
            new Class<?>[] {IEditorInput.class, IRepositoryEditorInput.class}, (proxy, method, args) -> switch (method.getName()) {
                case "getId" -> id;
                case "getName" -> "SyntheticBatch";
                case "getVersion" -> version;
                default -> throw new AssertionError(method);
            }));
    }

    private static IEditorReference reference(String editorId, IEditorInput input, IEditorPart editor) {
        return stub(IEditorReference.class, (proxy, method, args) -> switch (method.getName()) {
            case "getId" -> editorId;
            case "getEditorInput" -> input;
            case "getEditor" -> editor;
            default -> throw new AssertionError(method);
        });
    }

    private static <T> T stub(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
