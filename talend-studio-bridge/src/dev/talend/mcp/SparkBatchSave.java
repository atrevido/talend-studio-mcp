package dev.talend.mcp;

import static dev.talend.mcp.McpActivator.designResource;
import static dev.talend.mcp.McpActivator.fileOf;
import static dev.talend.mcp.McpActivator.modelRevision;
import static dev.talend.mcp.McpActivator.quote;
import static dev.talend.mcp.McpActivator.snapshotItem;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;
import static org.talend.commons.runtime.model.repository.ERepositoryStatus.LOCK_BY_USER;

import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.emf.ecore.resource.impl.ResourceSetImpl;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.talend.commons.runtime.model.repository.ERepositoryStatus;
import org.talend.core.model.general.Project;
import org.talend.core.model.properties.ItemState;
import org.talend.core.model.properties.Property;
import org.talend.core.model.properties.PropertiesPackage;
import org.talend.designer.core.model.utils.emf.talendfile.ConnectionType;
import org.talend.designer.core.model.utils.emf.talendfile.ElementParameterType;
import org.talend.designer.core.model.utils.emf.talendfile.NodeType;
import org.talend.designer.core.model.utils.emf.talendfile.ProcessType;
import org.talend.designer.mapreduce.mapRedProperties.MapReduceProcessItem;
import org.talend.repository.model.IProxyRepositoryFactory;

/** Single-target transaction for the two structural Spark Batch edits. */
final class SparkBatchSave {
    private final IProxyRepositoryFactory factory;
    private final Supplier<String> activeProject;
    private final Predicate<String> editorOpen;
    private final Planner planner;
    private final Path backupRoot;

    @FunctionalInterface
    interface Planner {
        SparkBatchGraph.Plan plan(ProcessType original, EditJobGraph.Request request) throws Exception;
    }

    SparkBatchSave(IProxyRepositoryFactory factory, Supplier<String> activeProject, Predicate<String> editorOpen, Planner planner) {
        this(factory, activeProject, editorOpen, planner, Path.of(System.getProperty("user.home"), ".talend-mcp"));
    }

    SparkBatchSave(IProxyRepositoryFactory factory, Supplier<String> activeProject, Predicate<String> editorOpen, Planner planner,
            Path backupRoot) {
        this.factory = factory;
        this.activeProject = activeProject;
        this.editorOpen = editorOpen;
        this.planner = planner;
        this.backupRoot = backupRoot;
    }

    private record Identity(String id, String label, String version, String path, URI props, URI design) {
        String receipt() {
            return ",\"id\":" + quote(id) + ",\"label\":" + quote(label)
                + ",\"version\":" + quote(version) + ",\"type\":\"MapReduceProcessItemImpl\"";
        }
    }

    private record LockStamp(String user, String application, Long time) {
        boolean absent() { return "".equals(user) && "".equals(application) && time == null; }
        boolean complete() { return user != null && !user.isBlank() && application != null && !application.isBlank() && time != null; }
    }

    private record Readback(MapReduceProcessItem item, ProcessType design, String revision) {}

    private record SaveHandles(Property property, ProcessType design, Resource props, Resource graph, ResourceSet resources) {
        static SaveHandles capture(MapReduceProcessItem item) {
            Property property = item.getProperty();
            ProcessType design = item.getProcess();
            return new SaveHandles(property, design, property.eResource(), design.eResource(), property.eResource().getResourceSet());
        }

        String attachmentLoss(MapReduceProcessItem item) {
            Resource prop = property.eResource(), process = design.eResource();
            if (item.eResource() == null) return "item-resource-missing";
            if (prop == null) return "properties-resource-missing";
            if (process == null) return "design-resource-missing";
            if (prop.getResourceSet() == null) return "properties-resource-set-missing";
            if (process.getResourceSet() == null) return "design-resource-set-missing";
            return prop.getResourceSet() != process.getResourceSet() ? "resource-set-mismatch" : null;
        }

        private boolean sameObjects(MapReduceProcessItem item) {
            return item.eGet(PropertiesPackage.Literals.ITEM__PROPERTY, false) == property
                && item.eGet(PropertiesPackage.Literals.PROCESS_ITEM__PROCESS, false) == design;
        }

        boolean stableAttachment(MapReduceProcessItem item) {
            return sameObjects(item) && item.eResource() == props && property.eResource() == props
                && design.eResource() == graph && props.getResourceSet() == resources && graph.getResourceSet() == resources;
        }

        boolean verifyDetach(MapReduceProcessItem item, Identity pinned, ProcessType expected) {
            // Read the original handles without resolving them or treating a replacement as evidence.
            var state = item.eGet(PropertiesPackage.Literals.ITEM__STATE, false);
            require(sameObjects(item), "post-save-model-handles-changed");
            require(pinned.id.equals(property.getId()) && pinned.label.equals(property.getLabel())
                && pinned.version.equals(property.getVersion())
                && state instanceof ItemState itemState && !itemState.isDeleted() && Objects.equals(pinned.path, itemState.getPath()),
                "post-save-detached-identity-changed");
            require(pinned.props.equals(props.getURI()) && pinned.design.equals(graph.getURI()),
                "post-save-detached-resource-uri-changed");
            require(retained(item.eResource(), props) && retained(property.eResource(), props),
                "post-save-detached-properties-attachment-changed");
            Resource currentGraph = design.eResource();
            // The native MapReduce save handler can move the same ProcessType into its
            // XmiResourceManager's resource at the same URI, leaving the properties untouched.
            boolean nativeGraphTransfer = currentGraph != null && currentGraph != graph
                && item.eResource() == props && property.eResource() == props && props.getResourceSet() == resources
                && graph.getResourceSet() == resources && currentGraph.getResourceSet() != null
                && currentGraph.getResourceSet() != resources && pinned.design.equals(currentGraph.getURI())
                && !graph.getContents().contains(design);
            require(retained(currentGraph, graph) || nativeGraphTransfer, "post-save-detached-design-attachment-changed");
            if (design.eResource() != null || !design.eIsProxy()) {
                require(sameDesign(expected, design), "live Spark Batch graph changed during detachment");
            }
            return nativeGraphTransfer;
        }

        private boolean retained(Resource actual, Resource prior) {
            return actual == null || actual == prior && (actual.getResourceSet() == resources || actual.getResourceSet() == null);
        }
    }

    private static final class Attempt {
        boolean lockCalled;
        boolean saveCalled;
        String backupId;

        String backupField() { return backupId == null ? "" : ",\"backupId\":" + quote(backupId); }
    }

    String edit(Project project, EditJobGraph.Request request) {
        var attempt = new Attempt();
        try {
            return transact(project, request, attempt);
        } catch (Exception | LinkageError problem) {
            return failure(attempt.saveCalled, attempt.saveCalled ? "afterSave" : "preflight", diagnostic(problem),
                attempt.lockCalled ? releaseField("ownership or release could not be verified") : "",
                ",\"dryRun\":" + request.dryRun() + attempt.backupField());
        }
    }

    private String transact(Project project, EditJobGraph.Request request, Attempt attempt) throws Exception {
        require(request.ops().size() == 1 && request.sparkBatch(), "expected a single Spark Batch operation");
        MapReduceProcessItem item = resolve(project, request.id(), null);
        Identity identity = identity(item);
        closed(identity.id);
        require(!factory.isUserReadOnlyOnCurrentProject(), "current project is read-only");
        var status = factory.getStatus(item);
        require(free(status) && stamp(item).absent(),
            "cannot prove the Spark Batch repository lock is clear");
        var op = Json.map(request.ops().getFirst());
        String kind = (String) op.get("op");
        if ("setSparkJavaCode".equals(kind)) {
            require(identity.version.equals(op.get("expectedVersion")), "spark-batch-version-mismatch");
        }
        boolean replace = "replaceSparkJoblet".equals(kind);
        if (replace) {
            try {
                // Revision serialization and EMF comparison run before planning. Do not let
                // either resolve a proxy in the affected downstream tMap before validation.
                checkReplacementMapper(item.getProcess(), op.get("node"));
            } catch (SparkBatchGraph.Refusal refused) {
                return planRefusal(request, refused.reason());
            }
        }
        String before = modelRevision(item);
        require(before != null && (request.expectedRevision() == null || request.expectedRevision().equals(before)),
            "revision missing or changed; refresh the graph and preview again");
        ProcessType baseline = copy(item.getProcess(), !replace);
        verifyDisk(item, baseline);
        SparkBatchGraph.Plan plan;
        try {
            plan = planner.plan(copy(baseline, !replace), request);
        } catch (SparkBatchGraph.Refusal refused) {
            return planRefusal(request, refused.reason());
        } catch (IllegalArgumentException refused) {
            // The planner can call vendor services. Don't relay arbitrary exception text.
            return planRefusal(request, null);
        } catch (Exception | LinkageError problem) {
            return failure(false, "plan", diagnostic(problem), "", ",\"dryRun\":" + request.dryRun());
        }
        ProcessType expected = plan.expected();
        require(expected != null && !sameDesign(baseline, expected), "Spark Batch operation produced no graph change");
        require(before.equals(modelRevision(item)) && sameDesign(baseline, item.getProcess()),
            "Spark Batch graph changed during planning");
        String changes = identity.receipt() + ",\"changes\":[" + plan.diff() + "]";
        if (request.dryRun()) {
            return "{\"ok\":true,\"dryRun\":true,\"applied\":false,\"revision\":" + quote(before) + changes + "}";
        }
        String receipt = ",\"dryRun\":false,\"previousRevision\":" + quote(before) + changes;
        var context = factory.getRepositoryContext();
        var user = context == null ? null : context.getUser();
        require(user != null && user.getLogin() != null && !user.getLogin().isBlank(), "cannot identify the repository user");
        closed(identity.id);
        require(resolve(project, identity.id, identity) == item && before.equals(modelRevision(item))
            && released(item), "Spark Batch target changed before acquiring the repository lock");
        long since = System.currentTimeMillis();
        LockStamp acquired;
        try {
            attempt.lockCalled = true;
            if (!factory.lock(item)) {
                return failure(false, "lock", "could not acquire the repository lock", "", receipt);
            }
            acquired = acquired(item, user.getLogin(), since);
        } catch (Exception | LinkageError problem) {
            // A thrown acquisition does not prove which client owns a same-user stamp.
            return failure(false, "lock", diagnostic(problem),
                releaseField("ownership could not be verified"), receipt);
        }

        Delta delta = null;
        boolean rollbackUnverified = false;
        String attachmentReason = null;
        String substage = null;
        String lookupObject = null;
        Readback splitReadback = null;
        MapReduceProcessItem releaseItem = item;
        String stage = "verifyBaseline";
        String error = null;
        try {
            assertLocked(project, identity, item, acquired);
            require(before.equals(modelRevision(item)), "locked Spark Batch revision changed");
            Map<String, byte[]> backup = snapshotItem(item);
            require(backup != null, "cannot snapshot the locked Spark Batch resources");
            verifyDisk(item, baseline);
            require(sameDesign(baseline, item.getProcess()), "locked Spark Batch graph changed");

            stage = "mutate";
            delta = Delta.stage(item.getProcess(), expected, kind, op);
            delta.apply();
            require(sameDesign(expected, item.getProcess()), "native Spark Batch graph does not match the plan before save");

            stage = "preSave";
            assertLocked(project, identity, item, acquired);
            require(sameFiles(backup), "Spark Batch resources changed after the locked snapshot");
            require(sameDesign(expected, item.getProcess()), "native Spark Batch graph changed before save");
            stage = "backup";
            attempt.backupId = persistBackup(item, backup);
            stage = "preSave";
            assertLocked(project, identity, item, acquired);
            require(sameFiles(backup), "Spark Batch resources changed after the locked snapshot");
            require(sameDesign(expected, item.getProcess()), "native Spark Batch graph changed before save");
            SaveHandles handles = SaveHandles.capture(item);
            stage = "save";
            attempt.saveCalled = true;
            factory.save(project, item, true);
            stage = "verifyLive";
            attachmentReason = handles.attachmentLoss(item);
            if (attachmentReason != null) {
                releaseItem = null;
                stage = "verifyDetached";
                substage = "original-handles";
                boolean transferred = handles.verifyDetach(item, identity, expected);
                substage = "resolve-visible";
                closed(identity.id);
                var view = lookup(project, identity.id);
                Property visibleProperty = view.getProperty();
                if (visibleProperty != null && visibleProperty.getItem() != null) {
                    lookupObject = visibleProperty.getItem() == item ? "same" : "distinct";
                }
                MapReduceProcessItem fresh = checkedItem(project, visibleProperty);
                require(fresh.getProperty() == visibleProperty, "visible Spark Batch property does not match the item");
                boolean split = transferred && splitResources(fresh);
                verifyView(view, identity.id, identity, identity(fresh, split));
                substage = "acquired-stamp";
                require((split || fresh != item) && holdsLock(fresh, acquired),
                    "original Spark Batch lock could not be proven on the fresh target");
                substage = "expected-live-graph";
                require(sameDesign(expected, fresh.getProcess()), "fresh detached Spark Batch graph does not match the plan");
                substage = "independent-disk";
                verifyDisk(fresh, expected);
                if (split) {
                    // A second split is eligible only after proving the actual native transfer again.
                    substage = "original-handles";
                    require(handles.verifyDetach(item, identity, expected), "original Spark Batch transfer changed");
                    verifyPinnedIdentity(identity, identity(item, true));
                    substage = "acquired-stamp";
                    require(holdsLock(item, acquired), "original Spark Batch lock changed before reload");
                    closed(identity.id);
                    verifyPinnedIdentity(identity, identity(fresh, true));
                    require(holdsLock(fresh, acquired), "visible Spark Batch lock changed before reload");
                    var candidateDesign = fresh.getProcess();
                    substage = "expected-live-graph";
                    require(sameDesign(expected, candidateDesign), "visible Spark Batch graph changed before reload");
                    substage = "independent-disk";
                    verifyDisk(fresh, expected);
                    substage = "reload-verify";
                    require(project.getTechnicalLabel().equals(activeProject.get()), "Spark Batch edit project changed");
                    closed(identity.id);
                    require(fresh.getProperty() == visibleProperty && visibleProperty.getItem() == fresh
                        && splitResources(item) && splitResources(fresh), "split Spark Batch reload target changed");
                    var property = factory.reload(visibleProperty);
                    splitReadback = readReloaded(project, identity, property, current -> current != item && current != fresh
                        && current.getProperty() != handles.property && current.getProperty() != visibleProperty
                        && current.getProcess() != handles.design && current.getProcess() != candidateDesign,
                        current -> holdsLock(current, acquired), expected);
                }
                releaseItem = fresh;
            } else {
                boolean stableAttachment = handles.stableAttachment(item);
                if (!stableAttachment) releaseItem = null;
                verifyPinnedIdentity(identity, identity(item));
                require(stableAttachment, "post-save-attachment-handles-changed");
                require(sameDesign(expected, item.getProcess()), "post-save-live-graph-mismatch");
                stage = "verifyPersisted";
                verifyDisk(item, expected);
            }
        } catch (Exception | LinkageError problem) {
            error = diagnostic(problem);
            if (delta != null && !attempt.saveCalled) {
                try {
                    delta.revert();
                    rollbackUnverified = !sameDesign(baseline, item.getProcess());
                } catch (Exception | LinkageError rollback) {
                    rollbackUnverified = true;
                }
            }
        }

        // Even if save threw, don't unlock using the possibly dirty/stale writable model.
        // Reload and confirm the exact current lock before the one native release attempt.
        boolean detached = attachmentReason != null;
        if (detached && releaseItem != null) substage = "release-verify";
        Release release = releaseItem == null ? new Release(null, null, error)
            : release(project, identity, releaseItem, acquired, detached ? expected : null, splitReadback);
        if (detached && releaseItem != null && release.locked == null) substage = "reload-verify";
        try {
            if (error == null) {
                stage = detached ? "verifyDetachedRepository" : "verifyRepository";
                if (!verifiedReadback(release.locked, expected, before)
                        || release.released != null && !verifiedReadback(release.released, expected, before)) {
                    error = "repository reread did not confirm the requested Spark Batch graph";
                } else if (release.error != null) {
                    stage = "releaseLock";
                    error = "repository lock release could not be verified";
                }
            }
        } catch (Exception | LinkageError problem) {
            error = diagnostic(problem);
        }
        String attachment = detached ? ",\"attachmentReason\":" + quote(attachmentReason) : "";
        if (substage != null) attachment += ",\"substage\":" + quote(substage);
        if (lookupObject != null) attachment += ",\"lookupObject\":" + quote(lookupObject);
        if (error != null) {
            return failure(attempt.saveCalled || rollbackUnverified, stage, error, releaseField(release.error), receipt + attempt.backupField()
                + attachment + (rollbackUnverified ? ",\"rollback\":\"unverified\"" : ""));
        }
        return "{\"ok\":true,\"applied\":true,\"lockRelease\":\"verified\",\"revision\":"
            + quote(release.released.revision) + receipt + attempt.backupField() + attachment + "}";
    }

    private static boolean verifiedReadback(Readback readback, ProcessType expected, String priorRevision) {
        return readback != null && sameDesign(expected, readback.design) && !priorRevision.equals(readback.revision);
    }

    private static String planRefusal(EditJobGraph.Request request, String reason) {
        return failure(false, "plan", "Spark Batch operation is not valid for the selected graph", "",
            ",\"dryRun\":" + request.dryRun() + (reason == null ? "" : ",\"reason\":" + quote(reason)));
    }

    private static void checkReplacementMapper(ProcessType process, Object removed) {
        if (!(removed instanceof String id)) return;
        ConnectionType outgoing = null;
        for (Object value : process.getConnection()) {
            var edge = (ConnectionType) value;
            if (!id.equals(edge.getSource())) continue;
            if (outgoing != null) return; // Planner will reject the ambiguous topology.
            outgoing = edge;
        }
        if (outgoing == null || outgoing.getTarget() == null) return;
        for (Object value : process.getNode()) {
            var node = (NodeType) value;
            if (!"tMap".equals(node.getComponentName())) continue;
            var name = EditJobGraph.parameter(node.getElementParameter(), "UNIQUE_NAME");
            if (name != null && outgoing.getTarget().equals(name.getValue())) {
                SparkBatchGraph.checkMapperProxies(node);
                return;
            }
        }
    }

    private static String failure(boolean unknown, String stage, String error, String release, String receipt) {
        return "{\"ok\":false,\"applied\":" + (unknown ? "\"unknown\"" : "false")
            + ",\"stage\":" + quote(stage) + ",\"error\":" + quote(error) + release + receipt + "}";
    }

    private static String releaseField(String failure) {
        return failure == null ? ",\"lockRelease\":\"verified\"" : ",\"lockRelease\":\"unverified\",\"lockReleaseFailure\":"
            + "{\"stage\":\"releaseLock\",\"reason\":" + quote(failure) + "}";
    }

    private static final class Refusal extends IllegalStateException {
        Refusal(String message) { super(message); }
    }

    private static void require(boolean valid, String message) {
        if (!valid) throw new Refusal(message);
    }

    private static String diagnostic(Throwable problem) {
        return problem instanceof Refusal || problem instanceof WindowsSparkBackup.Failure
            ? problem.getMessage() : problem.getClass().getSimpleName();
    }

    private void closed(String id) { require(!editorOpen.test(id), "Spark Batch editor is open; close it first"); }

    private MapReduceProcessItem resolve(Project project, String id, Identity pinned) throws Exception {
        return resolve(project, id, pinned, false);
    }

    private MapReduceProcessItem resolve(Project project, String id, Identity pinned, boolean requireBacklink) throws Exception {
        var result = lookup(project, id);
        Property property = result.getProperty();
        MapReduceProcessItem item = checkedItem(project, property);
        require(!requireBacklink || item.getProperty() == property && property.getItem() == item,
            "visible Spark Batch property does not match the item");
        verifyView(result, id, pinned, identity(item));
        return item;
    }

    private org.talend.core.model.repository.IRepositoryViewObject lookup(Project project, String id) throws Exception {
        require(project.getTechnicalLabel().equals(activeProject.get()), "Spark Batch edit project changed");
        var result = factory.getLastVersion(project, id);
        require(result != null && !result.isDeleted() && id.equals(result.getId()), "active Spark Batch Job not found by exact ID");
        return result;
    }

    private static void verifyView(org.talend.core.model.repository.IRepositoryViewObject result, String id, Identity pinned, Identity actual) {
        require(id.equals(actual.id) && actual.version.equals(result.getVersion()) && actual.label.equals(result.getLabel())
            && (pinned == null || pinned.equals(actual)), "Spark Batch repository identity changed");
    }

    private MapReduceProcessItem checkedItem(Project project, Property property) {
        require(property != null && property.getItem() instanceof MapReduceProcessItem, "target is not a Spark Batch Job");
        var item = (MapReduceProcessItem) property.getItem();
        var design = item.getProcess();
        require("MapReduceProcessItemImpl".equals(item.getClass().getSimpleName()) && design != null && !design.eIsProxy()
            && "Spark".equals(property.getAdditionalProperties().get("FRAMEWORK"))
            && "Spark".equals(design.getFramework()) && "Big_Data_Batch".equals(design.getJobType())
            && item.getState() != null && !item.getState().isDeleted(), "target is not a loaded Spark Batch Job");
        var owner = factory.getProject(item);
        require(owner != null && project.getTechnicalLabel().equals(owner.getTechnicalLabel()),
            "Spark Batch Job does not belong to the requested project");
        return item;
    }

    private static Identity identity(MapReduceProcessItem item) {
        return identity(item, false);
    }

    private static boolean splitResources(MapReduceProcessItem item) {
        Resource props = item.getProperty().eResource();
        Resource design = designResource(item);
        return props != null && design != null && props.getResourceSet() != null
            && design.getResourceSet() != null && props.getResourceSet() != design.getResourceSet();
    }

    private static Identity identity(MapReduceProcessItem item, boolean allowSplit) {
        var property = item.getProperty();
        require(property != null, "property-missing");
        var props = property.eResource();
        var design = designResource(item);
        require(props != null, "properties-resource-missing");
        require(design != null, "design-resource-missing");
        require(props == item.eResource(), "property-item-resource-mismatch");
        require(props != design, "properties-design-resource-alias");
        require(props.getResourceSet() != null, "properties-resource-set-missing");
        require(design.getResourceSet() != null, "design-resource-set-missing");
        require(allowSplit || props.getResourceSet() == design.getResourceSet(), "resource-set-mismatch");
        require(props.getURI() != null, "properties-uri-missing");
        require(design.getURI() != null, "design-uri-missing");
        require(property.getId() != null, "property-id-missing");
        require(property.getLabel() != null, "property-label-missing");
        require(property.getVersion() != null, "property-version-missing");
        synchronizedFile(props);
        synchronizedFile(design);
        return new Identity(property.getId(), property.getLabel(), property.getVersion(),
            item.getState().getPath(), props.getURI(), design.getURI());
    }

    private static void synchronizedFile(Resource resource) {
        URI uri = resource.getURI();
        if (uri.isPlatformResource()) {
            var file = ResourcesPlugin.getWorkspace().getRoot().getFile(new org.eclipse.core.runtime.Path(uri.toPlatformString(true)));
            require(file.exists() && file.isSynchronized(IResource.DEPTH_ZERO), "Spark Batch resource changed outside Studio; refresh first");
        }
    }

    private static void verifyPinnedIdentity(Identity pinned, Identity actual) {
        require(pinned.id.equals(actual.id), "repository-id-changed");
        require(pinned.label.equals(actual.label), "repository-label-changed");
        require(pinned.version.equals(actual.version), "repository-version-changed");
        require(Objects.equals(pinned.path, actual.path), "repository-item-path-changed");
        require(pinned.props.equals(actual.props), "properties-uri-changed");
        require(pinned.design.equals(actual.design), "design-uri-changed");
    }

    private LockStamp stamp(MapReduceProcessItem item) {
        var info = factory.getLockInfo(item);
        require(info != null, "Spark Batch repository lock status is unavailable");
        var date = info.getLockedDate();
        var stamp = new LockStamp(info.getUser(), info.getApplication(), date == null ? null : date.getTime());
        var state = item.getState();
        // Remote provider's authoritative lock is not necessarily stored in the EMF ItemState.
        require(state.isLocked()
            ? stamp.complete() && state.getLocker() != null && stamp.user.equals(state.getLocker().getLogin())
                && state.getLockDate() != null && stamp.time == state.getLockDate().getTime()
            : state.getLocker() == null && state.getLockDate() == null, "Spark Batch lock metadata is inconsistent");
        return stamp;
    }

    private LockStamp acquired(MapReduceProcessItem item, String user, long since) {
        LockStamp stamp = stamp(item);
        require(factory.getStatus(item) == LOCK_BY_USER && stamp.complete() && user.equals(stamp.user)
            && stamp.time >= since && stamp.time <= System.currentTimeMillis(), "Spark Batch lock acquisition could not be proven");
        return stamp;
    }

    private void assertLocked(Project project, Identity identity, MapReduceProcessItem item, LockStamp acquired) throws Exception {
        closed(identity.id);
        require(resolve(project, identity.id, identity) == item && holdsLock(item, acquired),
            "exclusive Spark Batch lock or live object changed");
    }

    private boolean holdsLock(MapReduceProcessItem item, LockStamp stamp) {
        return factory.getStatus(item) == LOCK_BY_USER && stamp.equals(stamp(item));
    }

    private boolean released(MapReduceProcessItem item) {
        return free(factory.getStatus(item)) && stamp(item).absent();
    }

    private static boolean free(ERepositoryStatus status) {
        return status == ERepositoryStatus.DEFAULT || status == ERepositoryStatus.NEW || status == ERepositoryStatus.EDITABLE;
    }

    private record Release(Readback locked, Readback released, String error) {}

    private Release release(Project project, Identity pinned, MapReduceProcessItem prior, LockStamp acquired,
            ProcessType expected, Readback alreadyReloaded) {
        Readback readback = null;
        try {
            readback = alreadyReloaded != null ? alreadyReloaded : reread(project, pinned, prior, item -> holdsLock(item, acquired));
            if (expected != null) {
                require(sameDesign(expected, readback.design) && sameDesign(expected, readback.item.getProcess()),
                    "reloaded detached Spark Batch graph does not match the plan");
                verifyDisk(readback.item, expected);
                require(pinned.equals(identity(readback.item)), "detached Spark Batch repository identity changed before release");
            }
            closed(pinned.id);
            require(holdsLock(readback.item, acquired), "Spark Batch lock changed before release");
            factory.unlock(readback.item);
            return new Release(readback, reread(project, pinned, readback.item, this::released), null);
        } catch (Exception | LinkageError failure) {
            return new Release(readback, null, diagnostic(failure));
        }
    }

    private Readback reread(Project project, Identity pinned, MapReduceProcessItem prior,
            Predicate<MapReduceProcessItem> lockCondition) throws Exception {
        require(project.getTechnicalLabel().equals(activeProject.get()), "Spark Batch edit project changed");
        closed(pinned.id);
        Property before = prior.getProperty();
        verifyPinnedIdentity(pinned, identity(prior));
        Property property = factory.reload(before);
        require(property != before, "native repository reload did not return an independently attached Spark Batch design");
        return readReloaded(project, pinned, property, current -> current != prior, lockCondition, null);
    }

    private Readback readReloaded(Project project, Identity pinned, Property property,
            Predicate<MapReduceProcessItem> independent, Predicate<MapReduceProcessItem> lockCondition,
            ProcessType expected) throws Exception {
        MapReduceProcessItem fresh = checkedItem(project, property);
        require((expected == null || fresh.getProperty() == property) && independent.test(fresh) && pinned.equals(identity(fresh)),
            "native repository reload did not return an independently attached Spark Batch design");
        require(lockCondition.test(fresh), "reloaded Spark Batch lock status could not be verified");
        // A visible lookup may unload the freshly read EMF objects; sample before doing it.
        ProcessType design = copy(fresh.getProcess());
        String revision = modelRevision(fresh);
        require(expected == null || sameDesign(expected, design), "reloaded detached Spark Batch graph does not match the plan");
        verifyDisk(fresh, design);
        if (expected != null) closed(pinned.id);
        MapReduceProcessItem visible = resolve(project, pinned.id, pinned, expected != null);
        require(expected == null || independent.test(visible), "visible Spark Batch repository model aliases an earlier handle");
        require(lockCondition.test(visible), "visible Spark Batch lock status could not be verified");
        require(revision != null && revision.equals(modelRevision(visible)) && sameDesign(design, visible.getProcess()),
            "the visible Spark Batch repository model disagrees with native reload");
        return new Readback(visible, design, revision);
    }

    static boolean sameDesign(EObject expected, EObject actual) {
        return new EcoreUtil.EqualityHelper() {
            @Override
            protected boolean equalValues(Object left, Object right) {
                return left instanceof byte[] bytes && right instanceof byte[] other
                    ? Arrays.equals(bytes, other) : super.equalValues(left, right);
            }
        }.equals(expected, actual);
    }

    static <T extends EObject> T copy(T original) {
        return copy(original, true);
    }

    @SuppressWarnings("unchecked")
    private static <T extends EObject> T copy(T original, boolean resolveProxies) {
        var copier = new EcoreUtil.Copier(resolveProxies) {
            @Override
            protected void copyAttributeValue(EAttribute attribute, EObject source, Object value,
                    EStructuralFeature.Setting setting) {
                super.copyAttributeValue(attribute, source, value instanceof byte[] bytes ? bytes.clone() : value, setting);
            }
        };
        T copy = (T) copier.copy(original);
        copier.copyReferences();
        return copy;
    }

    private static void verifyDisk(MapReduceProcessItem item, ProcessType expected) throws Exception {
        Resource design = designResource(item);
        var file = fileOf(design);
        require(file != null && Files.isRegularFile(file.toPath()) && !Files.isSymbolicLink(file.toPath()),
            "cannot verify the persisted Spark Batch design");
        var independent = new ResourceSetImpl();
        independent.setResourceFactoryRegistry(design.getResourceSet().getResourceFactoryRegistry());
        independent.setPackageRegistry(design.getResourceSet().getPackageRegistry());
        Resource persisted = independent.createResource(design.getURI());
        require(persisted != null, "no native resource factory for the Spark Batch design");
        try (var input = Files.newInputStream(file.toPath())) {
            persisted.load(input, Map.of());
        }
        var graph = EcoreUtil.getObjectByType(persisted.getContents(), expected.eClass());
        require(persisted.getErrors().isEmpty() && graph instanceof ProcessType actual && sameDesign(expected, actual),
            "persisted Spark Batch design does not match the expected graph");
    }

    private static boolean sameFiles(Map<String, byte[]> backup) throws Exception {
        for (var entry : backup.entrySet()) {
            Path file = Path.of(entry.getKey());
            if (Files.isSymbolicLink(file) || !Arrays.equals(entry.getValue(), Files.readAllBytes(file))) return false;
        }
        return true;
    }

    private static final Set<PosixFilePermission> PRIVATE_DIRECTORY = PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> PRIVATE_FILE = PosixFilePermissions.fromString("rw-------");

    private String persistBackup(MapReduceProcessItem item, Map<String, byte[]> snapshot) throws Exception {
        Path root = backupRoot.toAbsolutePath().normalize();
        requireOutsideProject(root, item.eResource());
        requireOutsideProject(root, designResource(item));
        byte[] design = snapshot.get(fileOf(designResource(item)).getCanonicalPath());
        byte[] props = snapshot.get(fileOf(item.eResource()).getCanonicalPath());
        require(design != null && props != null, "Spark Batch backup does not have both locked snapshots");

        String id = "graph-backup-" + UUID.randomUUID();
        if (java.io.File.separatorChar == '\\') {
            WindowsSparkBackup.write(root, id, design, props);
            return id;
        }
        require(root.equals(root.toRealPath()), "Spark Batch backup parent is not a real, non-symlink path");
        UserPrincipal owner = root.getFileSystem().getUserPrincipalLookupService()
            .lookupPrincipalByName(System.getProperty("user.name"));
        protectedParent(root, owner);
        protectedParent(root.getParent(), owner);
        Path directory = Files.createDirectory(root.resolve(id), PosixFilePermissions.asFileAttribute(PRIVATE_DIRECTORY));
        PosixFileAttributes attrs = Files.readAttributes(directory, PosixFileAttributes.class, NOFOLLOW_LINKS);
        require(attrs.isDirectory() && owner.equals(attrs.owner()) && PRIVATE_DIRECTORY.equals(attrs.permissions()),
            "Spark Batch backup directory is not private");
        writeBackup(directory.resolve("design.item"), design, owner);
        writeBackup(directory.resolve("locked.properties"), props, owner);
        // Flush the files and both directory entries before authorizing a native save.
        forceDirectory(directory);
        forceDirectory(root);
        return id;
    }

    private static void protectedParent(Path path, UserPrincipal owner) throws Exception {
        PosixFileAttributes attrs = Files.readAttributes(path, PosixFileAttributes.class, NOFOLLOW_LINKS);
        require(attrs.isDirectory() && owner.equals(attrs.owner())
            && !attrs.permissions().contains(PosixFilePermission.GROUP_WRITE)
            && !attrs.permissions().contains(PosixFilePermission.OTHERS_WRITE), "Spark Batch backup parent is not protected");
    }

    private static void requireOutsideProject(Path root, Resource resource) throws Exception {
        Path projectDir;
        if (resource.getURI().isPlatformResource()) {
            var file = ResourcesPlugin.getWorkspace().getRoot()
                .getFile(new org.eclipse.core.runtime.Path(resource.getURI().toPlatformString(true)));
            var location = file.getProject().getLocation();
            require(location != null, "Spark Batch project location is unavailable");
            projectDir = location.toFile().toPath();
        } else {
            projectDir = fileOf(resource).toPath().getParent();
        }
        require(!root.startsWith(projectDir.toRealPath()), "Spark Batch backup must be outside the project");
    }

    private static void writeBackup(Path path, byte[] bytes, UserPrincipal owner) throws Exception {
        try (FileChannel output = FileChannel.open(path, Set.of(CREATE_NEW, WRITE, NOFOLLOW_LINKS),
                PosixFilePermissions.asFileAttribute(PRIVATE_FILE))) {
            PosixFileAttributes attrs = Files.readAttributes(path, PosixFileAttributes.class, NOFOLLOW_LINKS);
            require(attrs.isRegularFile() && owner.equals(attrs.owner()) && PRIVATE_FILE.equals(attrs.permissions()),
                "Spark Batch backup file is not private");
            ByteBuffer data = ByteBuffer.wrap(bytes);
            while (data.hasRemaining()) output.write(data);
            output.force(true);
        }
        try (var input = Channels.newInputStream(FileChannel.open(path, READ, NOFOLLOW_LINKS))) {
            require(Arrays.equals(bytes, input.readAllBytes()), "Spark Batch backup bytes could not be verified");
        }
    }

    private static void forceDirectory(Path path) throws Exception {
        try (FileChannel directory = FileChannel.open(path, READ, NOFOLLOW_LINKS)) {
            directory.force(true);
        }
    }

    /** Only the planner's two positional list deltas are applied; the expected graph stays detached. */
    private static final class Delta {
        private record Change(Runnable apply, Runnable revert) {}
        private final List<Change> changes = new ArrayList<>();
        private int attempted;

        @SuppressWarnings("unchecked")
        static Delta stage(ProcessType live, ProcessType expected, String kind, Map<String, Object> op) {
            var delta = new Delta();
            List<NodeType> nodes = live.getNode(), nextNodes = expected.getNode();
            List<ConnectionType> edges = live.getConnection(), nextEdges = expected.getConnection();
            if ("normalizeSparkJavaFlags".equals(kind)) {
                require(nextNodes.size() == nodes.size() && nextEdges.size() == edges.size(),
                    "unexpected Spark Batch normalization list sizes");
                delta.flags(nodes, nextNodes, op.get("node"));
                return delta;
            }
            if ("setSparkJavaCode".equals(kind)) {
                require(nextNodes.size() == nodes.size() && nextEdges.size() == edges.size(),
                    "unexpected Spark Batch CODE plan list sizes");
                delta.code(nodes, nextNodes, Json.list(op.get("updates")));
                return delta;
            }
            boolean insert = "insertSparkJava".equals(kind);
            int additional = insert ? 1 : 0;
            require(nextNodes.size() == nodes.size() + additional && nextEdges.size() == edges.size() + additional,
                "unexpected Spark Batch plan list sizes");
            if (insert) {
                delta.append(nodes, copy(nextNodes.getLast()));
                delta.append(edges, copy(nextEdges.getLast()));
            } else {
                int replaced = -1;
                for (int i = 0; i < nodes.size(); i++) {
                    if (sameDesign(nodes.get(i), nextNodes.get(i))) continue;
                    require(replaced < 0, "Spark Batch replacement changes more than one node");
                    replaced = i;
                }
                require(replaced >= 0, "Spark Batch replacement has no changed node");
                int index = replaced;
                delta.assign(() -> nodes.get(index), next -> nodes.set(index, next), copy(nextNodes.get(index)));
            }
            int incoming = 0, outgoing = 0;
            for (int i = 0; i < edges.size(); i++) {
                ConnectionType edge = edges.get(i), next = nextEdges.get(i);
                if (sameDesign(edge, next)) continue;
                if (!Objects.equals(edge.getTarget(), next.getTarget())) {
                    delta.assign(edge::getTarget, edge::setTarget, next.getTarget());
                    incoming++;
                } else {
                    delta.assign(edge::getSource, edge::setSource, next.getSource());
                    delta.assign(edge::getConnectorName, edge::setConnectorName, next.getConnectorName());
                    delta.assign(edge::getMetaname, edge::setMetaname, next.getMetaname());
                    delta.assign(() -> outputId(edge), value -> {
                        if (value == null) edge.unsetOutputId();
                        else edge.setOutputId(value);
                    }, outputId(next));
                    outgoing++;
                }
            }
            require(incoming == 1 && outgoing == (insert ? 0 : 1), "unexpected Spark Batch plan edge changes");
            return delta;
        }

        private void flags(List<NodeType> live, List<NodeType> expected, Object id) {
            int matched = javaNode(live, id);
            for (String name : List.of("START", "SUBTREE_START", "END_OF_FLOW")) {
                ElementParameterType current = flag(live.get(matched), name);
                ElementParameterType next = flag(expected.get(matched), name);
                require("false".equals(next.getValue()), "Spark Batch normalization requires false planned flags");
                assign(current::getValue, current::setValue, next.getValue());
            }
        }

        private void code(List<NodeType> live, List<NodeType> expected, List<?> updates) {
            var seen = new HashSet<String>();
            require(!updates.isEmpty(), "empty Spark Batch CODE updates");
            for (Object raw : updates) {
                var update = Json.map(raw);
                require(update.get("node") instanceof String id && seen.add(id.toLowerCase(Locale.ROOT))
                    && update.get("code") instanceof String,
                    "invalid or duplicate Spark Batch CODE target");
                int index = javaNode(live, update.get("node"));
                require(index == javaNode(expected, update.get("node")), "Spark Batch CODE plan moved a target");
                ElementParameterType current = codeParam(live.get(index));
                ElementParameterType next = codeParam(expected.get(index));
                require(update.get("code").equals(next.getValue()), "Spark Batch CODE plan differs from the requested value");
                assign(current::getValue, current::setValue, next.getValue());
            }
        }

        private static int javaNode(List<NodeType> live, Object id) {
            int matched = -1;
            for (int i = 0; i < live.size(); i++) {
                var name = EditJobGraph.parameter(live.get(i).getElementParameter(), "UNIQUE_NAME");
                if (!(id instanceof String key) || name == null || !key.equalsIgnoreCase(name.getValue())) continue;
                require(key.equals(name.getValue()) && matched < 0, "Spark Batch tJava target is ambiguous");
                matched = i;
            }
            require(id instanceof String && matched >= 0 && "tJava".equals(live.get(matched).getComponentName()),
                "Spark Batch target is not an exact tJava node");
            return matched;
        }

        private static ElementParameterType codeParam(NodeType node) {
            ElementParameterType found = null;
            for (Object value : node.getElementParameter()) {
                var p = (ElementParameterType) value;
                if (!"CODE".equalsIgnoreCase(p.getName())) continue;
                require(found == null && "CODE".equals(p.getName()) && "MEMO_EDITOR_JAVA".equals(p.getField()) && p.getValue() != null,
                    "Spark Batch CODE is not a unique native Java value");
                found = p;
            }
            require(found != null, "Spark Batch CODE parameter is missing");
            return found;
        }

        private static ElementParameterType flag(NodeType node, String name) {
            ElementParameterType found = null;
            for (Object value : node.getElementParameter()) {
                var parameter = (ElementParameterType) value;
                if (!name.equals(parameter.getName())) continue;
                require(found == null && "CHECK".equals(parameter.getField())
                    && ("true".equals(parameter.getValue()) || "false".equals(parameter.getValue())),
                    "Spark Batch normalization flag is not an unambiguous CHECK");
                found = parameter;
            }
            require(found != null, "Spark Batch normalization flag is missing");
            return found;
        }

        private static Integer outputId(ConnectionType edge) {
            return edge.isSetOutputId() ? edge.getOutputId() : null;
        }

        private <T> void assign(Supplier<T> read, Consumer<T> write, T value) {
            T before = read.get();
            if (!Objects.equals(before, value)) {
                changes.add(new Change(() -> write.accept(value), () -> {
                    if (Objects.equals(value, read.get())) write.accept(before);
                }));
            }
        }

        private <T> void append(List<T> target, T item) {
            changes.add(new Change(() -> target.add(item), () -> target.remove(item)));
        }

        void apply() {
            while (attempted < changes.size()) changes.get(attempted++).apply.run();
        }

        void revert() {
            while (attempted > 0) changes.get(--attempted).revert.run();
        }
    }
}
