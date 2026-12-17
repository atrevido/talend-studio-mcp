package dev.talend.mcp;

import static dev.talend.mcp.McpActivator.quote;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.talend.commons.runtime.model.repository.ERepositoryStatus.LOCK_BY_USER;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import org.eclipse.core.resources.IResource;
import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.ui.IEditorReference;
import org.eclipse.ui.PartInitException;
import org.eclipse.ui.PlatformUI;
import org.talend.commons.runtime.model.repository.ERepositoryStatus;
import org.talend.core.language.ECodeLanguage;
import org.talend.core.model.general.Project;
import org.talend.core.model.properties.Property;
import org.talend.core.model.properties.RoutineItem;
import org.talend.core.model.repository.IRepositoryEditorInput;
import org.talend.core.repository.model.ProxyRepositoryFactory;
import org.talend.core.repository.utils.URIHelper;
import org.talend.repository.ProjectManager;
import org.talend.repository.model.IProxyRepositoryFactory;

final class StudioRoutine {
    private static final String READ = "routineRead ";
    private static final String WRITE = "routineWrite ";
    private static final String STATUS = "routineStatus ";
    private static final String JAVA_EDITOR = "org.talend.designer.core.ui.editor.StandAloneTalendJavaEditor";
    private static final int SOURCE_LIMIT = 512_000;
    private static final Pattern PROJECT = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,62}");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Pattern REVISION = Pattern.compile("[0-9a-f]{64}");
    private static final Set<String> READ_FIELDS = Set.of("project", "item");
    private static final Set<String> WRITE_FIELDS = Set.of("project", "item", "source", "expectedRevision", "dryRun", "confirm");
    private static final Set<String> STUDIO_REFRESH_REQUIRED = ConcurrentHashMap.newKeySet();

    @FunctionalInterface
    interface Gate {
        String run(boolean dryRun, Callable<String> action) throws Exception;
    }

    private record Request(String project, String id, String expectedRevision, String source, boolean dryRun, boolean status) {
        boolean write() { return source != null; }
        String key() { return project + "/" + id; }
    }

    private record Identity(String project, String id, String version, String label, String path) {
        String json() {
            return ",\"project\":" + quote(project) + ",\"id\":" + quote(id)
                + ",\"version\":" + quote(version) + ",\"label\":" + quote(label);
        }

        String revision(byte[] source) throws Exception {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(String.join("\0", project, id, version, label, Objects.toString(path, ""), "").getBytes(UTF_8));
            return HexFormat.of().formatHex(digest.digest(source));
        }
    }

    private record Location(URI property, URI content) {}

    private record Snapshot(RoutineItem item, Identity identity, Location location, byte[] bytes, String source, String revision) {}

    private static final class Refusal extends IllegalStateException {
        final String reason;

        Refusal(String reason, String message) {
            super(message);
            this.reason = reason;
        }
    }

    private record LockStamp(String user, String application, Long time) {
        boolean absent() { return "".equals(user) && "".equals(application) && time == null; }
        boolean complete() { return user != null && !user.isBlank() && application != null && !application.isBlank() && time != null; }
    }

    private record LockFailure(String stage, String errorClass, String reason, String detail) {
        LockFailure(String stage, String errorClass) { this(stage, errorClass, null); }
        LockFailure(String stage, String errorClass, String reason) { this(stage, errorClass, reason, null); }
        LockFailure(String stage, Throwable failure) { this(stage, failure.getClass().getSimpleName()); }
    }

    private final IProxyRepositoryFactory factory;
    private final Supplier<Project> currentProject;
    private final Supplier<? extends Iterable<IEditorReference>> editors;
    private final Set<String> refreshRequired;

    StudioRoutine(IProxyRepositoryFactory factory, Supplier<Project> currentProject, Supplier<? extends Iterable<IEditorReference>> editors,
            Set<String> refreshRequired) {
        this.factory = factory;
        this.currentProject = currentProject;
        this.editors = editors;
        this.refreshRequired = refreshRequired;
    }

    static String dispatch(String line, Gate gate) {
        return dispatch(line, gate, () -> new StudioRoutine(ProxyRepositoryFactory.getInstance(),
            () -> ProjectManager.getInstance().getCurrentProject(), StudioRoutine::editorReferences, STUDIO_REFRESH_REQUIRED));
    }

    static String dispatch(String line, Gate gate, Supplier<StudioRoutine> studio) {
        Request request;
        try {
            request = parse(line);
        } catch (IllegalArgumentException failure) {
            return error(false, "validate", failure.getMessage(), new Refusal("invalid-request", failure.getMessage()), "");
        }
        try {
            // The caller supplies the bridge's shared write lock and SWT UI dispatcher.
            return gate.run(request.dryRun(), () -> studio.get().execute(request));
        } catch (Exception | LinkageError failure) {
            return error(request.dryRun() ? false : "unknown", request.status() ? "status" : request.write() ? "save" : "read",
                "Studio routine operation did not complete", failure, "");
        }
    }

    private static Request parse(String line) {
        boolean write = line.startsWith(WRITE);
        boolean status = line.startsWith(STATUS);
        if (!write && !status && !line.startsWith(READ)) throw new IllegalArgumentException("expected a routine bridge command");
        Map<String, Object> input;
        try {
            // JSON escapes can expand one UTF-16 code unit to six characters.
            if (line.length() > 6 * SOURCE_LIMIT + 1024) throw new IllegalArgumentException();
            input = Json.map(Json.parse(line.substring(write ? WRITE.length() : status ? STATUS.length() : READ.length())));
        } catch (RuntimeException failure) {
            throw new IllegalArgumentException("invalid routine request JSON or size");
        }
        if (!(write ? WRITE_FIELDS : READ_FIELDS).containsAll(input.keySet())) {
            throw new IllegalArgumentException("unknown routine request field");
        }
        String project = requireMatch(input.get("project"), PROJECT, "expected the current project technical name");
        String id = requireMatch(input.get("item"), ID, "expected an exact routine repository ID");
        if (!write) return new Request(project, id, null, null, true, status);
        boolean dryRun = flag(input, "dryRun", true);
        boolean confirm = flag(input, "confirm", false);
        if (!dryRun && !confirm) throw new IllegalArgumentException("write refused: pass dryRun=false and confirm=true explicitly");
        String expected = !dryRun || input.containsKey("expectedRevision")
            ? requireMatch(input.get("expectedRevision"), REVISION, "expectedRevision must be a lowercase SHA-256 pin") : null;
        if (!(input.get("source") instanceof String source) || source.length() > SOURCE_LIMIT
            || source.isBlank() || source.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("expected nonblank Java source text within the size limit");
        }
        if (!UTF_8.newEncoder().canEncode(source)) throw new IllegalArgumentException("source must be valid UTF-8 text");
        return new Request(project, id, expected, source, dryRun, false);
    }

    private static String requireMatch(Object value, Pattern pattern, String error) {
        if (value instanceof String text && pattern.matcher(text).matches()) return text;
        throw new IllegalArgumentException(error);
    }

    private static boolean flag(Map<String, Object> input, String key, boolean fallback) {
        if (!input.containsKey(key)) return fallback;
        if (input.get(key) instanceof Boolean value) return value;
        throw new IllegalArgumentException(key + " must be a boolean");
    }

    private static Iterable<IEditorReference> editorReferences() {
        var editors = new ArrayList<IEditorReference>();
        for (var window : PlatformUI.getWorkbench().getWorkbenchWindows()) {
            for (var page : window.getPages()) {
                editors.addAll(Arrays.asList(page.getEditorReferences()));
            }
        }
        return editors;
    }

    private void checkEditors(String id, boolean write) {
        for (var reference : editors.get()) checkEditor(reference, id, write);
    }

    static void checkEditor(IEditorReference reference, String id, boolean write) {
        boolean dirty = reference.isDirty();
        if (!write && !dirty) return;
        boolean nativeJavaEditor = JAVA_EDITOR.equals(reference.getId());
        String editorItem = null;
        try {
            // Native RoutineEditorInput extends RepositoryEditorInput. This is the repository ID,
            // not the generated Java file's name or path.
            if (reference.getEditorInput() instanceof IRepositoryEditorInput input) editorItem = input.getId();
        } catch (PartInitException failure) {
            if (!nativeJavaEditor) return;
        }
        if (nativeJavaEditor && (editorItem == null || editorItem.isBlank())) {
            throw new Refusal("editor-identity-unverified", "cannot verify the Talend Java editor identity; close it first");
        }
        if (id.equals(editorItem)) throw new Refusal(dirty ? "editor-dirty" : "editor-open", dirty
            ? "routine editor has unsaved changes" : "routine editor is open; close it first");
    }

    private String status(Project project, String id) throws Exception {
        Snapshot cached = resolve(project, id, true);
        ERepositoryStatus repositoryStatus = null;
        String lock = "unknown";
        try {
            repositoryStatus = factory.getStatus(cached.item());
            LockStamp stamp = lockStamp(cached.item());
            if (stamp != null && stateConsistent(cached.item(), stamp)) {
                if (stamp.complete() && repositoryStatus == LOCK_BY_USER) lock = "held-by-current-user";
                else if (stamp.complete() && repositoryStatus == ERepositoryStatus.LOCK_BY_OTHER) lock = "held-by-other";
                else if (stamp.absent() && unlockedStatus(repositoryStatus)) lock = "unlocked";
            }
        } catch (RuntimeException | LinkageError failure) {
            // An unavailable or internally inconsistent provider status is not evidence of an unlocked routine.
        }
        boolean open = false;
        boolean dirty = false;
        boolean uncertain = false;
        for (var reference : editors.get()) {
            try {
                boolean routine = JAVA_EDITOR.equals(reference.getId());
                var part = reference.getEditor(false); // Do not restore an editor or resolve its saved input.
                String editorItem = part != null && part.getEditorInput() instanceof IRepositoryEditorInput input ? input.getId() : null;
                if (id.equals(editorItem)) {
                    open = true;
                    dirty |= reference.isDirty();
                } else if (routine && (editorItem == null || editorItem.isBlank())) {
                    uncertain = true;
                }
            } catch (RuntimeException | LinkageError failure) {
                uncertain = true;
            }
        }
        return "{\"ok\":true" + cached.identity().json() + ",\"revision\":" + quote(cached.revision())
            + ",\"cacheOnly\":true,\"persistedVerified\":false,\"repositoryStatus\":"
            + quote(repositoryStatus == null ? null : repositoryStatus.name())
            + ",\"lock\":{\"state\":" + quote(lock) + ",\"authoritative\":false}"
            + ",\"editor\":{\"open\":" + open + ",\"dirty\":" + dirty + ",\"uncertain\":" + uncertain + "}}";
    }

    private String execute(Request request) {
        String stage = request.status() ? "status" : request.write() ? (request.dryRun() ? "preview" : "pre-save") : "read";
        try {
            Project project = pinnedProject(request.project());
            if (request.status()) return status(project, request.id());
            checkEditors(request.id(), request.write());
            Snapshot before = resolve(project, request.id());
            if (refreshRequired.contains(request.key())) {
                if (request.write()) return error(false, "refresh", "routine requires a fresh Studio repository reload", null,
                    reason("refresh-required"));
                stage = "refresh";
                // Do not reload over an editor buffer, even if it is currently clean.
                checkEditors(request.id(), true);
                before = refreshAndVerifyCache(project, before.identity(), before.item());
                refreshRequired.remove(request.key());
            }
            if (!request.write()) return "{\"ok\":true" + before.identity().json()
                + ",\"revision\":" + quote(before.revision()) + ",\"source\":" + quote(before.source()) + "}";

            var status = factory.getStatus(before.item());
            if (status == null || !status.isPotentiallyEditable()) {
                throw new Refusal("lock-unavailable", "routine is not available for an exclusive repository lock");
            }
            String revision = before.revision();
            if (request.expectedRevision() != null && !request.expectedRevision().equals(revision)) {
                throw new Refusal("revision-mismatch", "routine revision changed; reread the source and preview again");
            }
            byte[] replacement = request.source().getBytes(UTF_8);
            String proposed = before.identity().revision(replacement);
            boolean changed = !Arrays.equals(before.bytes(), replacement);
            if (request.dryRun()) return receipt(before, true, false, revision)
                + ",\"proposedRevision\":" + quote(proposed) + ",\"changed\":" + changed + "}";
            return save(request, project, before, replacement, proposed, changed);
        } catch (Exception | LinkageError failure) {
            return error(false, stage, "refresh".equals(stage) ? "routine requires a fresh Studio repository reload"
                : "Studio routine operation did not complete", failure, "");
        }
    }

    private Project pinnedProject(String requested) {
        Project project = currentProject.get();
        if (project == null || !requested.equals(project.getTechnicalLabel())) {
            throw new Refusal("project-mismatch", "requested project is not current in Studio");
        }
        if (project.getLanguage() != ECodeLanguage.JAVA) throw new Refusal("project-not-java", "current Studio project is not Java");
        return project;
    }

    private Snapshot resolve(Project project, String id) throws Exception {
        return resolve(project, id, false);
    }

    private Snapshot resolve(Project project, String id, boolean cacheOnly) throws Exception {
        pinnedProject(project.getTechnicalLabel());
        var object = factory.getLastVersion(project, id);
        if (object == null || object.isDeleted() || !id.equals(object.getId())) {
            throw new Refusal("routine-not-found", "active routine not found by exact ID");
        }
        return snapshot(project, id, object.getProperty(), cacheOnly);
    }

    private Snapshot snapshot(Project project, String id, Property property, boolean cacheOnly) throws Exception {
        if (property == null || !id.equals(property.getId())) throw new Refusal("repository-identity-changed", "routine identity changed");
        if (!(property.getItem() instanceof RoutineItem item) || item.isBuiltIn() || item.getState() == null
            || item.getState().isDeleted() || item.getContent() == null) {
            throw new Refusal("routine-kind-unsupported", "target is not an existing custom Java routine");
        }
        var owner = factory.getProject(item);
        if (owner == null || !project.getTechnicalLabel().equals(owner.getTechnicalLabel())) {
            throw new Refusal("routine-owner-mismatch", "routine does not belong to the current project");
        }
        if (!cacheOnly) {
            checkWorkspaceResource(property.eResource());
            checkWorkspaceResource(item.getContent().eResource());
        }
        var identity = new Identity(project.getTechnicalLabel(), id, property.getVersion(), property.getLabel(), item.getState().getPath());
        byte[] raw = item.getContent().getInnerContent();
        if (raw == null || identity.version() == null || identity.label() == null) {
            throw new Refusal("routine-data-missing", "routine source or repository identity is missing");
        }
        byte[] bytes = raw.clone();
        String source = cacheOnly ? null : UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        return new Snapshot(item, identity, location(item), bytes, source, identity.revision(bytes));
    }

    private static Location location(RoutineItem item) {
        var props = item.getProperty().eResource();
        var content = item.getContent().eResource();
        if (props == null || props != item.eResource() || content == null || props.getResourceSet() == null
            || props.getResourceSet() != content.getResourceSet() || props.getURI() == null || content.getURI() == null) return null;
        return new Location(props.getURI(), content.getURI());
    }

    private static void checkWorkspaceResource(Resource resource) {
        if (resource == null || resource.getURI() == null || !resource.getURI().isPlatformResource()) return;
        var file = URIHelper.getFile(resource.getURI());
        if (file == null || !file.isSynchronized(IResource.DEPTH_ZERO) || !file.exists()) {
            throw new Refusal("workspace-resource-out-of-sync", "routine repository resource changed outside Studio; refresh it first");
        }
    }

    private static void requireEquivalent(Snapshot expected, Snapshot actual, String attachmentReason, String message) {
        if (!expected.identity().equals(actual.identity())) throw new Refusal("repository-identity-changed", message);
        if (!Objects.equals(expected.location(), actual.location())
            || (expected.item() != actual.item() && expected.location() == null)) {
            throw new Refusal(attachmentReason, message);
        }
    }

    private String save(Request request, Project project, Snapshot before, byte[] source, String proposed, boolean changed) {
        RoutineItem item = before.item();
        Identity identity = before.identity();
        var state = item.getState();
        var context = factory.getRepositoryContext();
        var user = context == null ? null : context.getUser();
        LockStamp initialLock = lockStamp(item);
        if (user == null || user.getLogin() == null || initialLock == null || !initialLock.absent()
            || !stateConsistent(item, initialLock)) {
            return error(false, "pre-save", "cannot acquire a fresh routine repository lock", null, reason("lock-unavailable"));
        }
        long since = System.currentTimeMillis();
        try {
            if (!factory.lock(item)) return error(false, "pre-save", "could not acquire the routine repository lock", null,
                reason("lock-refused"));
        } catch (Exception | LinkageError failure) {
            // Local Studio may stamp the item state before its repository lock save throws.
            refreshRequired.add(request.key());
            LockFailure cleanup = new LockFailure("lock-status", "IllegalStateException");
            try {
                if (item.getState() == state && state.isLocked() && state.getLocker() == user) {
                    LockStamp partial = acquiredStamp(item, user.getLogin(), since);
                    cleanup = recoverPartialLock(project, before, partial);
                }
            } catch (Exception | LinkageError secondary) {
                cleanup = new LockFailure("lock-status", secondary);
            }
            if (cleanup == null) refreshRequired.remove(request.key());
            return error(false, "pre-save", "could not acquire the routine repository lock", failure,
                reason("lock-acquire-failed") + releaseResult(cleanup == null, cleanup));
        }

        // A failure before the independent reload must not leave the pre-lock cache trusted.
        refreshRequired.add(request.key());
        LockStamp stamp;
        try {
            stamp = acquiredStamp(item, user.getLogin(), since);
        } catch (Exception | LinkageError failure) {
            return error(false, "pre-save", "could not acquire the routine repository lock", failure,
                reason("lock-ownership-unverified") + releaseResult(false, new LockFailure("lock-status", failure)));
        }
        boolean saveAttempted = false;
        Throwable problem = null;
        LockFailure releaseFailure = null;
        RoutineItem lockedItem = null;
        String checkReason = "pre-save-check-failed";
        try {
            checkEditors(identity.id(), true);
            try {
                if (!holdsLock(item, stamp)) throw new IllegalStateException();
            } catch (Exception | LinkageError failure) {
                return error(false, "pre-save", "could not acquire the routine repository lock", failure,
                    reason("lock-ownership-unverified") + releaseResult(false, new LockFailure("lock-status", failure)));
            }
            checkReason = "cached-lookup-failed";
            Snapshot cached = resolve(project, identity.id());

            // Eclipse resource sync only checks the workspace file, not Talend's cached EObject.
            // Once ownership is proven, reload before checking for conflicts, even for an apparent no-op.
            // A conflict must unlock the fresh object if the original cached revision changed.
            checkReason = "reload-failed";
            Snapshot persisted = reloadSnapshot(project, identity, item);
            lockedItem = persisted.item();
            checkReason = "repository-lookup-failed";
            Snapshot current = resolve(project, identity.id());
            String conflict = "routine changed while acquiring the exclusive repository lock";
            requireEquivalent(persisted, current, "reloaded-attachment-unverified", conflict);
            if (persisted.revision().equals(current.revision())) refreshRequired.remove(request.key());
            if (!holdsLock(lockedItem, stamp)) throw new Refusal("lock-ownership-unverified", conflict);
            if (!before.revision().equals(persisted.revision())) throw new Refusal("persisted-revision-changed", conflict);
            requireEquivalent(before, cached, "cached-attachment-unverified", conflict);
            if (!before.revision().equals(cached.revision())) throw new Refusal("cached-revision-changed", conflict);
            if (!before.revision().equals(current.revision())) throw new Refusal("repository-revision-changed", conflict);

            if (current.item() != lockedItem) {
                // Native save consumes the passed attached FileItem and its ResourceSet. A stable,
                // pinned repository view may be the writable item even when native reload returns
                // an independent EObject. Do not select an unproven replacement.
                Snapshot visible = resolve(project, identity.id());
                requireEquivalent(persisted, visible, "reloaded-attachment-unverified", conflict);
                if (!before.revision().equals(visible.revision())) throw new Refusal("repository-revision-changed", conflict);
                if (!holdsLock(current.item(), stamp) || !holdsLock(visible.item(), stamp)) {
                    throw new Refusal("lock-ownership-unverified", conflict);
                }
                if (visible.item() == current.item()) lockedItem = visible.item();
            }

            refreshRequired.add(request.key());
            if (changed) {
                checkReason = "stage-check-failed";
                var content = lockedItem.getContent();
                try {
                    content.setInnerContent(source.clone());
                    Snapshot staged = snapshot(project, identity.id(), lockedItem.getProperty(), false);
                    Snapshot observed = resolve(project, identity.id());
                    String stagingConflict = "routine changed before save";
                    requireEquivalent(persisted, staged, "staged-attachment-unverified", stagingConflict);
                    requireEquivalent(staged, observed, "staged-attachment-unverified", stagingConflict);
                    if (!proposed.equals(staged.revision())) throw new Refusal("staged-revision-changed", stagingConflict);
                    if (!proposed.equals(observed.revision())) throw new Refusal("staged-repository-revision-changed", stagingConflict);
                    if (!holdsLock(lockedItem, stamp) || (lockedItem != persisted.item() && !holdsLock(persisted.item(), stamp))
                        || (observed.item() != lockedItem && !holdsLock(observed.item(), stamp))) {
                        throw new Refusal("lock-ownership-unverified", stagingConflict);
                    }
                    saveAttempted = true;
                    factory.save(project, lockedItem);
                } catch (Exception | LinkageError failure) {
                    if (!saveAttempted) {
                        try {
                            if (lockedItem.getContent() == content && Arrays.equals(source, content.getInnerContent())) {
                                content.setInnerContent(before.bytes());
                            }
                            if (lockedItem.getContent() != content || !Arrays.equals(before.bytes(), content.getInnerContent())) {
                                throw new IllegalStateException();
                            }
                            refreshRequired.remove(request.key());
                        } catch (Exception | LinkageError secondary) {
                            releaseFailure = new LockFailure("prepare-unlock", secondary);
                        }
                    }
                    throw failure;
                }
            }
        } catch (Exception | LinkageError failure) {
            problem = failure;
        }

        RoutineItem unlockTarget = lockedItem;
        if (saveAttempted && problem != null) {
            // Save may have thrown before OR after writing. Never unlock a model containing
            // unproven staged bytes, and never write back an assumed pre-image.
            try {
                unlockTarget = refreshAndVerifyCache(project, identity, lockedItem).item();
            } catch (Exception | LinkageError failure) {
                return error("unknown", "save", "Studio could not save the routine", problem,
                    reason("save-failed") + releaseResult(false, new LockFailure("refresh-before-unlock", failure)));
            }
        }
        if (releaseFailure == null) {
            if (problem instanceof Refusal refused && "lock-ownership-unverified".equals(refused.reason)) {
                releaseFailure = new LockFailure("lock-status", "IllegalStateException", refused.reason);
            } else {
                releaseFailure = unlockTarget == null ? new LockFailure("refresh-before-unlock", problem)
                    : release(identity, unlockTarget, stamp);
            }
        }
        if (!saveAttempted && problem != null) {
            if (releaseFailure == null) releaseFailure = verifyVisibleRelease(project, identity, unlockTarget, stamp);
            return error(false, "pre-save", "Studio routine operation did not complete", problem,
                (problem instanceof Refusal ? "" : reason(checkReason)) + releaseResult(releaseFailure == null, releaseFailure));
        }

        Snapshot live = null;
        Throwable readbackFailure = null;
        boolean verifySavedRelease = saveAttempted && problem == null && releaseFailure == null;
        try {
            if (verifySavedRelease) {
                live = reloadSnapshot(project, identity, unlockTarget);
                // A repository lookup can unload the freshly read EMF instance. Capture its
                // attachment and lock evidence first; independently verify the visible view next.
                LockFailure reloadedLock = verifyAttachedRelease(live, stamp);
                Snapshot visible = resolve(project, identity.id());
                requireCacheMatches(live, visible);
                releaseFailure = compareSavedRelease(reloadedLock, verifyAttachedRelease(visible, stamp));
            } else {
                live = refreshAndVerifyCache(project, identity, unlockTarget);
                if (releaseFailure == null) releaseFailure = verifyVisibleRelease(project, identity, live.item(), stamp);
            }
            refreshRequired.remove(request.key());
        } catch (Exception | LinkageError failure) {
            readbackFailure = failure;
            if (releaseFailure == null) {
                String detail = verifySavedRelease && failure instanceof Refusal refused
                    && ("reloaded-attachment-unverified".equals(refused.reason) || "repository-identity-changed".equals(refused.reason))
                    ? "location-mismatch" : null;
                releaseFailure = new LockFailure("refresh-after-unlock", failure.getClass().getSimpleName(), null, detail);
            }
        }
        String release = releaseResult(releaseFailure == null, releaseFailure);
        if (problem != null) return error("unknown", "save", "Studio could not save the routine", problem, reason("save-failed") + release);
        if (readbackFailure != null) return error(saveAttempted ? "unknown" : false, "readback",
            saveAttempted ? "Studio could not verify the saved routine" : "Studio routine operation did not complete",
            readbackFailure, (readbackFailure instanceof Refusal ? "" : reason("persisted-readback-failed")) + release);
        if (!proposed.equals(live.revision()) || !Arrays.equals(source, live.bytes())) {
            return error(saveAttempted ? "unknown" : false, "readback", saveAttempted ? "routine readback differs after repository save"
                : "routine revision changed; reread the source and preview again", null, reason("persisted-readback-mismatch") + release);
        }
        if (releaseFailure != null) {
            return error(saveAttempted, "readback", saveAttempted ? "routine save returned but lock release could not be verified"
                : "Studio routine operation did not complete", null, reason("lock-release-unverified") + release);
        }
        return receipt(before, false, saveAttempted, live.revision()) + release + "}";
    }

    private LockFailure recoverPartialLock(Project project, Snapshot before, LockStamp stamp) {
        Identity identity = before.identity();
        Snapshot fresh;
        try {
            // Unlock may write through. Never pass the original (potentially stale) EObject.
            fresh = refreshAndVerifyCache(project, identity, before.item());
            requireEquivalent(before, fresh, "reloaded-attachment-unverified", "routine requires a fresh Studio repository reload");
        } catch (Exception | LinkageError failure) {
            return new LockFailure("refresh-before-unlock", failure);
        }
        LockFailure failure = release(identity, fresh.item(), stamp);
        return failure == null ? verifyVisibleRelease(project, identity, fresh.item(), stamp) : failure;
    }

    private Snapshot refreshAndVerifyCache(Project project, Identity identity, RoutineItem item) throws Exception {
        Snapshot fresh = reloadSnapshot(project, identity, item);
        requireCacheMatches(fresh, resolve(project, identity.id()));
        return fresh;
    }

    private static void requireCacheMatches(Snapshot fresh, Snapshot cached) {
        requireEquivalent(fresh, cached, "reloaded-attachment-unverified", "routine requires a fresh Studio repository reload");
        if (!fresh.revision().equals(cached.revision())) {
            throw new Refusal("cache-revision-unverified", "routine requires a fresh Studio repository reload");
        }
    }

    private Snapshot reloadSnapshot(Project project, Identity identity, RoutineItem item) throws Exception {
        pinnedProject(identity.project());
        checkEditors(identity.id(), true);
        Property prior = item.getProperty();
        Location storage = location(item);
        Property reloaded = factory.reload(prior);
        String refresh = "routine requires a fresh Studio repository reload";
        if (reloaded == prior) throw new Refusal("reload-not-independent", refresh);
        Snapshot fresh = snapshot(project, identity.id(), reloaded, false);
        if (fresh.item() == item) throw new Refusal("reload-not-independent", refresh);
        if (!identity.equals(fresh.identity())) throw new Refusal("repository-identity-changed", refresh);
        if (storage == null || !storage.equals(fresh.location())) throw new Refusal("reloaded-attachment-unverified", refresh);
        return fresh;
    }

    private LockStamp lockStamp(RoutineItem item) {
        var info = factory.getLockInfo(item);
        if (info == null) return null;
        var date = info.getLockedDate();
        return new LockStamp(info.getUser(), info.getApplication(), date == null ? null : date.getTime());
    }

    private static boolean stateConsistent(RoutineItem item, LockStamp stamp) {
        var state = item.getState();
        var locker = state.getLocker();
        var date = state.getLockDate();
        if (!state.isLocked()) return locker == null && date == null;
        return stamp.complete() && locker != null && date != null && stamp.user().equals(locker.getLogin())
            && stamp.time() == date.getTime();
    }

    private boolean holdsLock(RoutineItem item, LockStamp stamp) {
        return factory.getStatus(item) == LOCK_BY_USER && stamp.equals(lockStamp(item)) && stateConsistent(item, stamp);
    }

    private static boolean unlockedStatus(ERepositoryStatus status) {
        return status == ERepositoryStatus.DEFAULT || status == ERepositoryStatus.NEW || status == ERepositoryStatus.EDITABLE;
    }

    private LockStamp acquiredStamp(RoutineItem item, String user, long since) {
        LockStamp stamp = lockStamp(item);
        if (stamp == null || !stamp.complete() || !holdsLock(item, stamp) || !user.equals(stamp.user())
            || stamp.time() < since || stamp.time() > System.currentTimeMillis()) {
            throw new IllegalStateException();
        }
        return stamp;
    }

    private LockFailure release(Identity identity, RoutineItem acquired, LockStamp stamp) {
        try {
            Project project = pinnedProject(identity.project());
            Snapshot visible = resolve(project, identity.id(), true);
            if (!sameLocation(identity, acquired, visible) || !holdsLock(acquired, stamp)
                || (visible.item() != acquired && !holdsLock(visible.item(), stamp))) {
                return new LockFailure("lock-status", "IllegalStateException", "lock-ownership-unverified");
            }
        } catch (Exception | LinkageError failure) {
            return new LockFailure("lock-status", failure);
        }
        try {
            factory.unlock(acquired);
            return null;
        } catch (Exception | LinkageError failure) {
            return new LockFailure("unlock", failure);
        }
    }

    private static boolean sameLocation(Identity identity, RoutineItem item, Snapshot visible) {
        return identity.equals(visible.identity()) && (visible.item() == item
            || (visible.location() != null && visible.location().equals(location(item))));
    }

    private LockFailure verifyVisibleRelease(Project project, Identity identity, RoutineItem unlocked, LockStamp stamp) {
        try {
            // A void native unlock can do nothing. Check the provider's observed state again on
            // the exact visible item, without a second lock operation or workspace refresh.
            Snapshot visible = resolve(project, identity.id(), true);
            if (!sameLocation(identity, unlocked, visible)) {
                return new LockFailure("lock-status", "IllegalStateException", "lock-release-unknown");
            }
            LockFailure result = verifyRelease(unlocked, stamp);
            if (visible.item() == unlocked) return result;
            LockFailure fromView = verifyRelease(visible.item(), stamp);
            if (Objects.equals(result, fromView)) return result;
            if (result != null && "lock-release-unknown".equals(result.reason())) return result;
            if (fromView != null && "lock-release-unknown".equals(fromView.reason())) return fromView;
            return new LockFailure("lock-status", "IllegalStateException", "lock-release-unknown");
        } catch (Exception | LinkageError failure) {
            return new LockFailure("lock-status", failure.getClass().getSimpleName(), "lock-release-unknown");
        }
    }

    private LockFailure verifyRelease(RoutineItem item, LockStamp stamp) {
        try {
            var status = factory.getStatus(item);
            var visible = lockStamp(item);
            if (status == LOCK_BY_USER && stamp.equals(visible) && stateConsistent(item, visible)) {
                return new LockFailure("lock-status", "IllegalStateException", "lock-still-held");
            }
            if (unlockedStatus(status) && visible != null && visible.absent() && stateConsistent(item, visible)) {
                return null;
            }
            return new LockFailure("lock-status", "IllegalStateException", "lock-release-unknown");
        } catch (Exception | LinkageError failure) {
            return new LockFailure("lock-status", failure.getClass().getSimpleName(), "lock-release-unknown");
        }
    }

    private LockFailure verifyAttachedRelease(Snapshot view, LockStamp acquired) {
        try {
            if (view.location() == null || !view.location().equals(location(view.item()))) {
                return releaseUnknown("location-mismatch");
            }
            var status = factory.getStatus(view.item());
            var stamp = lockStamp(view.item());
            if (!view.location().equals(location(view.item()))) return releaseUnknown("location-mismatch");
            if (status != LOCK_BY_USER && !unlockedStatus(status)) return releaseUnknown("status-unrecognized");
            if (stamp == null) return releaseUnknown("stamp-unavailable");
            if ((status == LOCK_BY_USER && !acquired.equals(stamp)) || (unlockedStatus(status) && !stamp.absent())) {
                return releaseUnknown("stamp-conflict");
            }
            if (!stateConsistent(view.item(), stamp)) return releaseUnknown("state-conflict");
            return status == LOCK_BY_USER ? new LockFailure("lock-status", "IllegalStateException", "lock-still-held") : null;
        } catch (Exception | LinkageError failure) {
            return new LockFailure("lock-status", failure.getClass().getSimpleName(), "lock-release-unknown", "provider-exception");
        }
    }

    private static LockFailure compareSavedRelease(LockFailure reloaded, LockFailure visible) {
        if (Objects.equals(reloaded, visible)) return reloaded;
        if (unobserved(reloaded)) return reloaded;
        if (unobserved(visible)) return visible;
        return releaseUnknown("view-disagreement");
    }

    private static boolean unobserved(LockFailure failure) {
        return failure != null && ("provider-exception".equals(failure.detail()) || "location-mismatch".equals(failure.detail()));
    }

    private static LockFailure releaseUnknown(String detail) {
        return new LockFailure("lock-status", "IllegalStateException", "lock-release-unknown", detail);
    }

    private static String receipt(Snapshot before, boolean dryRun, boolean applied, String revision) {
        return "{\"ok\":true,\"dryRun\":" + dryRun + ",\"applied\":" + applied + before.identity().json()
            + ",\"previousRevision\":" + quote(before.revision()) + ",\"revision\":" + quote(revision);
    }

    private static String releaseResult(boolean verified, LockFailure failure) {
        return ",\"lockRelease\":" + quote(verified ? "verified" : "unverified")
            + (failure == null ? "" : ",\"lockReleaseError\":{\"stage\":" + quote(failure.stage())
                + ",\"errorClass\":" + quote(failure.errorClass()) + reason(failure.reason())
                + (failure.detail() == null ? "" : ",\"detail\":" + quote(failure.detail())) + "}");
    }

    private static String reason(String reason) {
        return reason == null ? "" : ",\"reason\":" + quote(reason);
    }

    private static String error(Object applied, String stage, String message, Throwable failure, String extra) {
        return "{\"ok\":false,\"applied\":" + (applied instanceof Boolean ? applied : quote("unknown"))
            + ",\"stage\":" + quote(stage) + ",\"error\":" + quote(failure instanceof Refusal ? failure.getMessage() : message)
            + (failure instanceof Refusal refused ? reason(refused.reason)
                : failure == null ? "" : ",\"errorClass\":" + quote(failure.getClass().getSimpleName()))
            + extra + "}";
    }
}
