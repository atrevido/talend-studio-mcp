package dev.talend.mcp;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.talend.commons.runtime.model.repository.ERepositoryStatus.DEFAULT;
import static org.talend.commons.runtime.model.repository.ERepositoryStatus.LOCK_BY_OTHER;
import static org.talend.commons.runtime.model.repository.ERepositoryStatus.LOCK_BY_USER;
import static org.talend.commons.runtime.model.repository.ERepositoryStatus.READ_ONLY;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

import org.eclipse.core.resources.IFile;
import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.resource.impl.ResourceImpl;
import org.eclipse.emf.ecore.resource.impl.ResourceSetImpl;
import org.eclipse.ui.IEditorInput;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IEditorReference;
import org.eclipse.ui.PartInitException;
import org.eclipse.ui.part.FileEditorInput;
import org.talend.commons.runtime.model.repository.ERepositoryStatus;
import org.talend.core.context.RepositoryContext;
import org.talend.core.model.general.Project;
import org.talend.core.model.properties.PropertiesFactory;
import org.talend.core.model.properties.Property;
import org.talend.core.model.properties.RoutineItem;
import org.talend.core.model.repository.IRepositoryEditorInput;
import org.talend.core.model.repository.IRepositoryViewObject;
import org.talend.core.model.repository.LockInfo;
import org.talend.repository.model.IProxyRepositoryFactory;
import org.talend.repository.ui.actions.routines.RoutineEditorInput;

/** Uses actual installed Talend model and editor input classes, without opening a workbench. */
public final class StudioRoutineTest {
    private static final PropertiesFactory EMF = PropertiesFactory.eINSTANCE;
    private static final String TARGET = "{\"project\":\"TEST_PROJECT\",\"item\":\"_routine\"";
    private static final String EDITOR = "org.talend.designer.core.ui.editor.StandAloneTalendJavaEditor";
    private static final String BEFORE = "package routines;\r\nclass Example {}\r\n";
    private static final String AFTER = "package routines;\nclass Example { String s = \"✓🚀\"; }\n";

    public static void main(String[] args) throws Exception {
        postSaveReloadViewIsUnloaded();
        partialLockRecovery();
        perItemLockDisagreement();
        noOpUnlockAfterConfirmedOperation();
        canonicalAttachedView();
        equivalentViewsAndUnprovenAttachments();
        statusIsReadOnly();
        incompleteLockEvidence();
        releaseIsVerifiedAfterConflict();
        cachedRevisionConflict();
        staleConfirmedNoOp();
        previewAndSave();
        nativeEditorGuards();
        refusals();
        ownershipChangesDuringReload();
        staleCacheBeforeSave();
        saveFailures();
        System.out.println("PASS: routine model preview/save/reload, native editor identity/dirty guards, concurrency and failure cases");
    }

    private static void postSaveReloadViewIsUnloaded() throws Exception {
        for (String view : List.of("matching", "stale", "foreign-lock", "read-only", "wrong-location", "detached",
            "provider-exception", "stamp-unavailable", "stamp-conflict", "state-conflict")) {
            var fixture = new Fixture();
            var pin = fixture.runRead();
            fixture.remoteLock = true;
            var retired = new ArrayList<RoutineItem>();
            fixture.itemStatus = item -> {
                if (item.eResource() == null) throw new IllegalStateException("model unloaded");
                if ("read-only".equals(view) && fixture.detachedReload != null) return READ_ONLY;
                if ("provider-exception".equals(view) && fixture.detachedReload != null) {
                    throw new UnsupportedOperationException("private provider details");
                }
                return "foreign-lock".equals(view) && !retired.isEmpty() && item == fixture.item() ? LOCK_BY_OTHER : fixture.status;
            };
            fixture.onPostSaveReload = () -> {
                var fresh = routine("_routine", "0.1", fixture.persisted);
                fixture.detachedReload = fresh;
                fixture.nullLockInfo = "stamp-unavailable".equals(view);
                if ("stamp-conflict".equals(view)) fixture.lockOverride = new LockInfo("private-user", "studio", null);
                if ("state-conflict".equals(view)) ((RoutineItem) fresh.getItem()).getState().setLockDate(new Date());
                fixture.beforeLookup = () -> {
                    fixture.beforeLookup = () -> {};
                    RoutineItem old = (RoutineItem) fresh.getItem();
                    var source = old.getContent().eResource();
                    fresh.eResource().unload();
                    source.unload();
                    equal(old.eResource(), null);
                    retired.add(old);
                    fixture.property = routine("_routine", "0.1", "stale".equals(view) ? BEFORE : fixture.persisted);
                    if ("wrong-location".equals(view)) attach(fixture.property, "different");
                    if ("detached".equals(view)) attach(fixture.property, "detached");
                    if ("state-conflict".equals(view)) fixture.item().getState().setLockDate(new Date());
                };
            };
            var saved = fixture.apply(pin, AFTER);
            equal(retired.size(), 1);
            equal(fixture.persisted, AFTER);
            equal(fixture.effects, List.of("lock", "reload", "save", "unlock", "reload"));
            if ("matching".equals(view)) {
                equal(saved.get("ok"), true);
                equal(saved.get("applied"), true);
                equal(saved.get("lockRelease"), "verified");
                equal(fixture.runStatus().get("revision"), saved.get("revision"));
                equal(Json.map(fixture.runStatus().get("lock")).get("state"), "unlocked");
            } else if ("stale".equals(view)) {
                equal(saved.get("ok"), false);
                equal(saved.get("applied"), "unknown");
                equal(saved.get("reason"), "cache-revision-unverified");
            } else if ("wrong-location".equals(view) || "detached".equals(view)) {
                equal(saved.get("ok"), false);
                equal(saved.get("applied"), "unknown");
                equal(saved.get("reason"), "reloaded-attachment-unverified");
                equal(Json.map(saved.get("lockReleaseError")).get("detail"), "location-mismatch");
            } else {
                equal(saved.get("ok"), false);
                equal(saved.get("applied"), true);
                equal(saved.get("lockRelease"), "unverified");
                equal(Json.map(saved.get("lockReleaseError")).get("reason"), "lock-release-unknown");
                equal(Json.map(saved.get("lockReleaseError")).get("detail"), switch (view) {
                    case "read-only" -> "status-unrecognized";
                    case "foreign-lock" -> "view-disagreement";
                    default -> view;
                });
                if ("provider-exception".equals(view)) {
                    equal(Json.map(saved.get("lockReleaseError")).get("errorClass"), "UnsupportedOperationException");
                    equal(saved.toString().contains("private provider details"), false);
                    equal(fixture.runRead().get("source"), AFTER);
                }
            }
        }
    }

    private static void partialLockRecovery() throws Exception {
        for (String evidence : List.of("fresh", "same-object", "stale-visible", "stamp-missing", "unlock-no-op")) {
            var fixture = new Fixture();
            var pin = fixture.runRead();
            fixture.persisted = AFTER; // Cache still holds BEFORE; another writer already persisted AFTER.
            if ("same-object".equals(evidence)) fixture.onReload = () -> {};
            if ("stale-visible".equals(evidence)) {
                fixture.onReload = () -> fixture.detachedReload = routine("_routine", "0.1", AFTER);
            }
            fixture.noOpUnlock = "unlock-no-op".equals(evidence);
            fixture.onLock = () -> {
                if ("stamp-missing".equals(evidence)) fixture.lockDate = null;
                throw new IllegalStateException("lock interrupted");
            };
            fixture.onUnlock = () -> fixture.persisted = Fixture.source(fixture.unlockItem);
            var refused = fixture.apply(pin, "class Replacement {}\n");
            equal(refused.get("reason"), "lock-acquire-failed");
            equal(refused.get("applied"), false);
            equal(fixture.persisted, AFTER);
            if ("fresh".equals(evidence)) {
                equal(refused.get("lockRelease"), "verified");
                equal(fixture.effects, List.of("lock", "reload", "unlock"));
                equal(fixture.refreshRequired.size(), 0);
                equal(fixture.runRead().get("source"), AFTER);
            } else {
                equal(refused.get("lockRelease"), "unverified");
                equal(fixture.effects, switch (evidence) {
                    case "stamp-missing" -> List.of("lock");
                    case "unlock-no-op" -> List.of("lock", "reload", "unlock");
                    default -> List.of("lock", "reload");
                });
                if (fixture.noOpUnlock) equal(Json.map(refused.get("lockReleaseError")).get("reason"), "lock-still-held");
                equal(fixture.refreshRequired.size(), 1);
            }
        }

        var fixture = new Fixture();
        var pin = fixture.runRead();
        fixture.persisted = AFTER;
        fixture.onLock = () -> fixture.lookupFailure = true;
        fixture.onUnlock = () -> fixture.persisted = Fixture.source(fixture.unlockItem);
        var refused = fixture.apply(pin, "class Replacement {}\n");
        equal(refused.get("reason"), "cached-lookup-failed");
        equal(refused.get("lockRelease"), "unverified");
        equal(fixture.effects, List.of("lock"));
        equal(fixture.persisted, AFTER);
        equal(fixture.refreshRequired.size(), 1);
        equal(fixture.runRead().get("source"), AFTER);
    }

    private static void perItemLockDisagreement() throws Exception {
        for (boolean cachedReportsForeign : List.of(false, true)) {
            var fixture = new Fixture();
            var before = fixture.runRead();
            fixture.remoteLock = true;
            fixture.independentReads = new ArrayList<>();
            var canonical = fixture.item();
            fixture.itemStatus = item -> !fixture.independentReads.isEmpty()
                && ((item == canonical) == cachedReportsForeign) ? LOCK_BY_OTHER : fixture.status;
            var refused = fixture.apply(before, AFTER);
            equal(refused.get("reason"), "lock-ownership-unverified");
            equal(refused.get("lockRelease"), "unverified");
            equal(fixture.effects, List.of("lock", "reload"));
            equal(fixture.persisted, BEFORE);
        }

        var afterUnlock = new Fixture();
        var before = afterUnlock.runRead();
        afterUnlock.remoteLock = true;
        afterUnlock.independentReads = new ArrayList<>();
        var canonical = afterUnlock.item();
        afterUnlock.itemStatus = item -> afterUnlock.independentReads.size() >= 2 && item == canonical ? LOCK_BY_USER : afterUnlock.status;
        var saved = afterUnlock.apply(before, AFTER);
        equal(saved.get("ok"), false);
        equal(saved.get("applied"), true);
        equal(saved.get("lockRelease"), "unverified");
        equal(Json.map(saved.get("lockReleaseError")).get("reason"), "lock-release-unknown");
        equal(afterUnlock.persisted, AFTER);
    }

    private static void noOpUnlockAfterConfirmedOperation() throws Exception {
        for (boolean changed : List.of(false, true)) {
            var fixture = new Fixture();
            var before = fixture.runRead();
            fixture.remoteLock = true;
            fixture.noOpUnlock = true;
            var saved = fixture.apply(before, changed ? AFTER : BEFORE);
            equal(saved.get("ok"), false);
            equal(saved.get("applied"), changed);
            equal(saved.get("reason"), "lock-release-unverified");
            equal(saved.get("lockRelease"), "unverified");
            equal(Json.map(saved.get("lockReleaseError")).get("reason"), "lock-still-held");
            equal(fixture.effects, changed ? List.of("lock", "reload", "save", "unlock", "reload")
                : List.of("lock", "reload", "unlock", "reload"));
            equal(fixture.persisted, changed ? AFTER : BEFORE);
            equal(fixture.status, LOCK_BY_USER);
        }
    }

    private static void canonicalAttachedView() throws Exception {
        var fixture = new Fixture();
        fixture.remoteLock = true;
        var initial = fixture.runRead();
        var canonical = fixture.item();
        fixture.independentReads = new ArrayList<>();
        var saved = fixture.apply(initial, AFTER);
        equal(saved.get("ok"), true);
        equal(saved.get("applied"), true);
        equal(fixture.persisted, AFTER);
        equal(fixture.runRead().get("source"), AFTER);
        var fresh = (RoutineItem) fixture.independentReads.getFirst().getItem();
        equal(fresh != canonical, true);
        equal(fresh.getContent().getInnerContent() != canonical.getContent().getInnerContent(), true);
        equal(Fixture.source(fresh), BEFORE); // Staging/saving mutated only the stable repository item.
        equal(fixture.unlockItem, canonical);
        equal(fixture.effects, List.of("lock", "reload", "save", "unlock", "reload"));
    }

    private static void equivalentViewsAndUnprovenAttachments() throws Exception {
        var fixture = new Fixture();
        fixture.aliasLookups = true;
        var initial = fixture.runRead();
        var saved = fixture.apply(initial, AFTER);
        equal(saved.get("ok"), true);
        equal(saved.get("applied"), true);
        equal(fixture.persisted, AFTER);
        equal(fixture.runRead().get("source"), AFTER);
        equal(fixture.effects, List.of("lock", "reload", "save", "unlock", "reload"));

        for (String location : List.of("detached", "different")) {
            var unproven = new Fixture();
            var before = unproven.runRead();
            unproven.onReload = () -> {
                unproven.property = routine("_routine", "0.1", BEFORE);
                unproven.aliasLookups = true;
                unproven.aliasLocation = location;
            };
            var refused = unproven.apply(before, AFTER);
            equal(refused.get("ok"), false);
            equal(refused.get("applied"), false);
            equal(refused.get("reason"), "reloaded-attachment-unverified");
            equal(unproven.persisted, BEFORE);
            equal(unproven.effects.contains("save"), false);
        }
    }

    private static void statusIsReadOnly() throws Exception {
        var fixture = new Fixture();
        var before = fixture.runRead();
        fixture.status = LOCK_BY_USER;
        fixture.lockDate = new Date();
        fixture.refreshRequired.add("TEST_PROJECT/_routine");
        var file = proxy(IFile.class, (method, args) -> { throw new AssertionError(method); });
        fixture.editors.add(reference(EDITOR, new RoutineEditorInput(file, fixture.item()), true));
        fixture.editors.add(proxy(IEditorReference.class, (method, args) -> switch (method) {
            case "getId" -> EDITOR;
            case "getEditor" -> {
                equal(args[0], false);
                yield null;
            }
            default -> throw new AssertionError("status must not restore editor input: " + method);
        }));
        var status = fixture.runStatus();
        equal(status, Map.ofEntries(Map.entry("ok", true), Map.entry("project", "TEST_PROJECT"), Map.entry("id", "_routine"),
            Map.entry("version", "0.1"), Map.entry("label", "Example"), Map.entry("revision", before.get("revision")),
            Map.entry("cacheOnly", true), Map.entry("persistedVerified", false), Map.entry("repositoryStatus", "LOCK_BY_USER"),
            Map.entry("lock", Map.of("state", "held-by-current-user", "authoritative", false)),
            Map.entry("editor", Map.of("open", true, "dirty", true, "uncertain", true))));
        equal(fixture.item().getState().isLocked(), false); // Git lock registry and ItemState are independent.
        equal(fixture.effects, List.of());
        equal(fixture.refreshRequired.size(), 1);
        fixture.statusFailure = true;
        var unknown = fixture.runStatus();
        equal(unknown.get("repositoryStatus"), null);
        equal(Json.map(unknown.get("lock")).get("state"), "unknown");
        var invalid = fixture.run("routineStatus " + TARGET + ",\"source\":\"forbidden\"}");
        equal(invalid.get("stage"), "validate");
        var missing = fixture.run("routineStatus {\"project\":\"TEST_PROJECT\",\"item\":\"_missing\"}");
        equal(missing.get("reason"), "routine-not-found");
        equal(fixture.effects, List.of());
    }

    private static void cachedRevisionConflict() throws Exception {
        var fixture = new Fixture();
        var before = fixture.runRead();
        fixture.onLock = () -> fixture.item().getContent().setInnerContent(AFTER.getBytes(UTF_8));
        var refused = fixture.apply(before, "class Replacement {}\n");
        equal(refused.get("reason"), "cached-revision-changed");
        equal(refused.get("lockRelease"), "verified");
        equal(fixture.effects, List.of("lock", "reload", "unlock"));
        equal(fixture.persisted, BEFORE);
    }

    private static void releaseIsVerifiedAfterConflict() throws Exception {
        for (boolean noOpUnlock : List.of(false, true)) {
            var fixture = new Fixture();
            var before = fixture.runRead();
            fixture.persisted = "package routines;\nclass Example { int prior = 9; }\n";
            fixture.remoteLock = true;
            fixture.noOpUnlock = noOpUnlock;
            var refused = fixture.apply(before, AFTER);
            equal(refused.get("reason"), "persisted-revision-changed");
            equal(refused.get("lockRelease"), noOpUnlock ? "unverified" : "verified");
            if (noOpUnlock) {
                var failure = Json.map(refused.get("lockReleaseError"));
                equal(failure.get("reason"), "lock-still-held");
            }
            equal(fixture.status, noOpUnlock ? LOCK_BY_USER : DEFAULT);
            equal(fixture.effects, List.of("lock", "reload", "unlock"));
        }
    }

    private static void incompleteLockEvidence() throws Exception {
        for (boolean brokenStamp : List.of(false, true)) {
            var fixture = new Fixture();
            var before = fixture.runRead();
            equal(Json.map(fixture.runStatus().get("lock")).get("state"), "unlocked");
            if (brokenStamp) fixture.lockOverride = new LockInfo("private-user", "private-app", null);
            else {
                fixture.item().getState().setLocker(fixture.context.getUser());
                fixture.item().getState().setLockDate(new Date());
            }
            equal(Json.map(fixture.runStatus().get("lock")).get("state"), "unknown");
            equal(fixture.apply(before, AFTER).get("reason"), "lock-unavailable");
            equal(fixture.effects, List.of());

            var duringUnlock = new Fixture();
            before = duringUnlock.runRead();
            duringUnlock.persisted = AFTER;
            duringUnlock.remoteLock = true;
            duringUnlock.afterUnlock = () -> {
                if (brokenStamp) duringUnlock.lockOverride = new LockInfo("private-user", "private-app", null);
                else {
                    duringUnlock.item().getState().setLocker(duringUnlock.context.getUser());
                    duringUnlock.item().getState().setLockDate(new Date());
                }
            };
            var refused = duringUnlock.apply(before, "class Replacement {}\n");
            equal(refused.get("reason"), "persisted-revision-changed");
            equal(refused.get("lockRelease"), "unverified");
            equal(Json.map(refused.get("lockReleaseError")).get("reason"), "lock-release-unknown");
            equal(duringUnlock.persisted, AFTER);
        }
    }

    private static void previewAndSave() throws Exception {
        var fixture = new Fixture();
        var initial = fixture.runRead();
        equal(initial.get("source"), BEFORE);
        var preview = fixture.runWrite(",\"source\":" + quote(AFTER));
        equal(preview.get("dryRun"), true);
        equal(preview.get("applied"), false);
        equal(preview.get("changed"), true);
        equal(preview.get("revision"), initial.get("revision"));
        equal(fixture.source(), BEFORE);
        equal(fixture.effects, List.of());

        var saved = fixture.apply(initial, AFTER);
        equal(saved.get("ok"), true);
        equal(saved.get("applied"), true);
        equal(saved.get("revision"), preview.get("proposedRevision"));
        equal(saved.get("previousRevision"), initial.get("revision"));
        equal(fixture.runRead().get("source"), AFTER);
        equal(fixture.effects, List.of("lock", "reload", "save", "unlock", "reload"));
        equal(fixture.status, DEFAULT);

        var noOp = fixture.apply(saved, AFTER);
        equal(noOp.get("ok"), true);
        equal(noOp.get("applied"), false);
        equal(noOp.get("revision"), saved.get("revision"));
        equal(fixture.effects, List.of("lock", "reload", "save", "unlock", "reload", "lock", "reload", "unlock", "reload"));
        equal(fixture.status, DEFAULT);
    }

    private static void nativeEditorGuards() throws Exception {
        var fixture = new Fixture();
        var file = proxy(IFile.class, (method, args) -> { throw new AssertionError(method); });
        var targetInput = new RoutineEditorInput(file, fixture.item());
        var foreignInput = new RoutineEditorInput(file, routine("_unrelated", "0.1", BEFORE).getItem());
        equal(((IRepositoryEditorInput) targetInput).getId(), "_routine");
        var initial = fixture.runRead();

        fixture.editors.add(reference(EDITOR, foreignInput, true));
        equal(fixture.runRead().get("ok"), true); // Dirty routine with another repository ID is irrelevant.
        fixture.editors.add(reference(EDITOR, targetInput, false));
        equal(fixture.runRead().get("ok"), true);
        error(fixture.apply(initial, AFTER), "close");
        fixture.editors.set(1, reference(EDITOR, targetInput, true));
        error(fixture.runRead(), "unsaved");
        error(fixture.apply(initial, AFTER), "unsaved");
        fixture.editors.set(1, reference(EDITOR, new FileEditorInput(file), true));
        error(fixture.runRead(), "identity");
        error(fixture.apply(initial, AFTER), "identity");
        fixture.editors.set(1, reference(EDITOR, null, true));
        error(fixture.runRead(), "identity");
        equal(fixture.effects, List.of());
        equal(fixture.source(), BEFORE);
    }

    private static void refusals() throws Exception {
        var fixture = new Fixture();
        var initial = fixture.runRead();
        error(fixture.runWrite(",\"source\":" + quote(AFTER) + ",\"dryRun\":false"), "confirm");
        error(fixture.runWrite(",\"source\":" + quote(AFTER) + ",\"dryRun\":false,\"confirm\":true"), "expectedRevision");
        error(fixture.runWrite(",\"source\":\"\\ud800\""), "UTF-8");
        error(fixture.runWrite(",\"source\":\"\\n \\t\""), "nonblank");
        fixture.property = routine("_routine", "0.2", BEFORE);
        error(fixture.apply(initial, AFTER), "revision"); // Same source, different item version.
        fixture.property = routine("_routine", "0.1", BEFORE);
        fixture.owner.setTechnicalLabel("REFERENCED");
        error(fixture.runRead(), "current project");
        fixture.owner.setTechnicalLabel("TEST_PROJECT");
        ((RoutineItem) fixture.item()).setBuiltIn(true);
        error(fixture.runRead(), "custom Java routine");
        fixture.property = routine("_other", "0.1", BEFORE);
        error(fixture.runRead(), "exact ID");
        fixture.property = routine("_routine", "0.1", BEFORE);
        fixture.status = LOCK_BY_OTHER;
        error(fixture.apply(initial, AFTER), "lock");
        equal(fixture.effects, List.of());

        fixture.status = DEFAULT;
        String concurrent = "package routines;\nclass Example { int concurrent = 42; }\n";
        fixture.onLock = () -> {
            fixture.persisted = concurrent;
            fixture.item().getContent().setInnerContent(concurrent.getBytes(UTF_8));
        };
        fixture.onUnlock = () -> {
            equal(Fixture.source(fixture.unlockItem), concurrent);
            fixture.persisted = Fixture.source(fixture.unlockItem);
        };
        error(fixture.apply(initial, AFTER), "changed while acquiring");
        equal(fixture.effects, List.of("lock", "reload", "unlock"));
        equal(fixture.status, DEFAULT);
        equal(fixture.persisted, concurrent);
        equal(fixture.runRead().get("source"), concurrent);
    }

    private static void staleCacheBeforeSave() throws Exception {
        for (boolean detached : List.of(false, true)) {
            var fixture = new Fixture();
            var initial = fixture.runRead();
            String persisted = "package routines;\nclass Example { int concurrent = 42; }\n";
            fixture.persisted = persisted; // The repository still returns cached A, while disk already has B.
            equal(fixture.runRead().get("source"), BEFORE);
            Runnable workingReload = fixture.onReload;
            if (detached) fixture.onReload = () -> fixture.detachedReload = routine("_routine", "0.1", persisted);
            fixture.onUnlock = () -> {
                var target = detached ? (RoutineItem) fixture.detachedReload.getItem() : fixture.item();
                equal(fixture.unlockItem, target);
                equal(Fixture.source(target), persisted);
                fixture.persisted = Fixture.source(target); // Even a write-through unlock must leave B intact.
            };
            var refused = fixture.apply(initial, AFTER);
            error(refused, "changed while acquiring");
            equal(fixture.effects, List.of("lock", "reload", "unlock"));
            equal(fixture.status, DEFAULT);
            equal(fixture.persisted, persisted);
            if (detached) {
                error(fixture.runRead(), "requires a fresh Studio repository reload");
                fixture.detachedReload = null;
                fixture.onReload = workingReload;
            }
            equal(fixture.runRead().get("source"), persisted);
        }
    }

    private static void ownershipChangesDuringReload() throws Exception {
        var fixture = new Fixture();
        var initial = fixture.runRead();
        Runnable workingReload = fixture.onReload;
        fixture.onReload = () -> {
            workingReload.run();
            fixture.status = LOCK_BY_OTHER; // The stamp alone is stale.
        };
        var refused = fixture.apply(initial, AFTER);
        error(refused, "changed while acquiring");
        equal(fixture.effects, List.of("lock", "reload"));
        equal(fixture.status, LOCK_BY_OTHER);
        equal(fixture.persisted, BEFORE);
        equal(fixture.runRead().get("source"), BEFORE);
    }

    private static void staleConfirmedNoOp() throws Exception {
        var fixture = new Fixture();
        var initial = fixture.runRead();
        String persisted = "package routines;\nclass Example { int alreadyChanged = 7; }\n";
        fixture.persisted = persisted;
        equal(fixture.runRead().get("source"), BEFORE);
        fixture.onUnlock = () -> {
            equal(Fixture.source(fixture.unlockItem), persisted);
            fixture.persisted = Fixture.source(fixture.unlockItem);
        };
        error(fixture.apply(initial, BEFORE), "changed while acquiring");
        equal(fixture.effects, List.of("lock", "reload", "unlock"));
        equal(fixture.status, DEFAULT);
        equal(fixture.persisted, persisted);
        equal(fixture.runRead().get("source"), persisted);
    }

    private static void saveFailures() throws Exception {
        for (String persisted : List.of(BEFORE, AFTER)) {
            var fixture = new Fixture();
            var initial = fixture.runRead();
            fixture.onSave = () -> {
                fixture.persisted = persisted; // Save can throw after writing or before writing.
                throw new IllegalStateException("sensitive exception text");
            };
            fixture.onUnlock = () -> {
                equal(fixture.source(), persisted);
                // Simulate a provider that saves through the native model during unlock.
                fixture.persisted = fixture.source();
            };
            var unknown = fixture.apply(initial, AFTER);
            error(unknown, "Studio could not save the routine", "unknown");
            equal(unknown.get("stage"), "save");
            equal(unknown.get("errorClass"), "IllegalStateException");
            equal(unknown.get("lockRelease"), "verified");
            equal(fixture.effects, List.of("lock", "reload", "save", "reload", "unlock", "reload"));
            equal(fixture.status, DEFAULT);
            equal(fixture.runRead().get("source"), persisted);
        }

        var noRefresh = new Fixture();
        var initial = noRefresh.runRead();
        noRefresh.onSave = () -> { throw new IllegalStateException("failed after staging"); };
        Runnable workingReload = noRefresh.onPostSaveReload;
        // Returning the same live Property does not reread persisted source or lock state.
        noRefresh.onPostSaveReload = () -> {};
        var blocked = noRefresh.apply(initial, AFTER);
        error(blocked, "Studio could not save the routine", "unknown");
        equal(blocked.get("lockReleaseError"), Map.of("stage", "refresh-before-unlock", "errorClass", "Refusal"));
        equal(noRefresh.effects, List.of("lock", "reload", "save", "reload"));
        equal(noRefresh.source(), AFTER); // Cached, not persisted.
        var reread = noRefresh.runRead();
        error(reread, "requires a fresh Studio repository reload");
        equal(reread.get("source"), null);
        equal(reread.get("stage"), "refresh");
        noRefresh.onPostSaveReload = workingReload;
        equal(noRefresh.runRead().get("source"), BEFORE);
        equal(noRefresh.effects, List.of("lock", "reload", "save", "reload", "reload", "reload"));
        equal(noRefresh.status, LOCK_BY_USER);

        var staleCache = new Fixture();
        initial = staleCache.runRead();
        staleCache.onSave = () -> { throw new IllegalStateException(); };
        // A detached persisted result alone isn't enough if getLastVersion still serves staged bytes.
        staleCache.onPostSaveReload = () -> staleCache.detachedReload = routine("_routine", "0.1", BEFORE);
        var cacheFailure = staleCache.apply(initial, AFTER);
        equal(cacheFailure.get("lockReleaseError"), Map.of("stage", "refresh-before-unlock", "errorClass", "Refusal"));
        error(staleCache.runRead(), "requires a fresh Studio repository reload");
        equal(staleCache.effects, List.of("lock", "reload", "save", "reload", "reload"));

        var unlockFails = new Fixture();
        initial = unlockFails.runRead();
        unlockFails.onSave = () -> { throw new IllegalArgumentException("sensitive primary error"); };
        unlockFails.onUnlock = () -> { throw new UnsupportedOperationException("sensitive secondary error"); };
        var failure = unlockFails.apply(initial, AFTER);
        error(failure, "Studio could not save the routine", "unknown");
        equal(failure.get("errorClass"), "IllegalArgumentException");
        equal(failure.get("lockRelease"), "unverified");
        equal(failure.get("lockReleaseError"), Map.of("stage", "unlock", "errorClass", "UnsupportedOperationException"));
        equal(unlockFails.runRead().get("source"), BEFORE);
        equal(unlockFails.status, LOCK_BY_USER);

        var statusFails = new Fixture();
        initial = statusFails.runRead();
        statusFails.onSave = () -> { throw new IllegalArgumentException(); };
        Runnable refresh = statusFails.onPostSaveReload;
        statusFails.onPostSaveReload = () -> {
            refresh.run();
            statusFails.statusFailure = true; // First lock-status check uses the fresh item.
            statusFails.onPostSaveReload = refresh;
        };
        var statusError = statusFails.apply(initial, AFTER);
        error(statusError, "Studio could not save the routine", "unknown");
        equal(statusError.get("lockReleaseError"), Map.of("stage", "lock-status", "errorClass", "IllegalStateException"));
        equal(statusFails.effects, List.of("lock", "reload", "save", "reload", "reload"));
        equal(statusFails.runRead().get("source"), BEFORE);

        var badReload = new Fixture();
        initial = badReload.runRead();
        badReload.onPostSaveReload = () -> badReload.property = routine("_routine", "0.1", BEFORE);
        error(badReload.apply(initial, AFTER), "readback", "unknown");
        equal(badReload.effects, List.of("lock", "reload", "save", "unlock", "reload"));

    }

    private static IEditorReference reference(String id, IEditorInput input, boolean dirty) {
        return proxy(IEditorReference.class, (method, args) -> switch (method) {
            case "getId" -> id;
            case "isDirty" -> dirty;
            case "getEditor" -> {
                equal(args[0], false);
                yield input == null ? null : proxy(IEditorPart.class, (name, ignored) -> {
                    if (!"getEditorInput".equals(name)) throw new AssertionError(name);
                    return input;
                });
            }
            case "getEditorInput" -> {
                if (input == null) throw new PartInitException("editor input not restored");
                yield input;
            }
            default -> throw new AssertionError(method);
        });
    }

    private static Property routine(String id, String version, String source) {
        var routine = EMF.createRoutineItem();
        var property = EMF.createProperty();
        property.setId(id);
        property.setVersion(version);
        property.setLabel("Example");
        property.setItem(routine);
        var state = EMF.createItemState();
        state.setPath("custom");
        routine.setState(state);
        var bytes = EMF.createByteArray();
        bytes.setInnerContent(source.getBytes(UTF_8));
        routine.setContent(bytes);
        attach(property, "same");
        return property;
    }

    private static void attach(Property property, String location) {
        var item = (RoutineItem) property.getItem();
        if (property.eResource() != null) {
            property.eResource().getContents().clear();
            item.getContent().eResource().getContents().clear();
        }
        if ("detached".equals(location)) return;
        var resources = new ResourceSetImpl();
        String base = "memory:/" + location + "/Example_" + property.getVersion();
        var meta = new LoadedResource(URI.createURI(base + ".properties"));
        var source = new LoadedResource(URI.createURI(base + ".item"));
        resources.getResources().add(meta);
        resources.getResources().add(source);
        meta.getContents().add(property);
        meta.getContents().add(item);
        source.getContents().add(item.getContent());
    }

    private static final class LoadedResource extends ResourceImpl {
        LoadedResource(URI uri) {
            super(uri);
            setLoaded(true);
        }
    }

    private static final class Fixture {
        final org.talend.core.model.properties.Project owner = EMF.createProject();
        final Project project = new Project("TEST_PROJECT");
        final RepositoryContext context = new RepositoryContext();
        final List<String> effects = new ArrayList<>();
        final List<IEditorReference> editors = new ArrayList<>();
        final HashSet<String> refreshRequired = new HashSet<>();
        Property property = routine("_routine", "0.1", BEFORE);
        String persisted = BEFORE;
        ERepositoryStatus status = DEFAULT;
        Runnable onLock = () -> {};
        Runnable onSave = () -> persisted = source();
        Runnable onReload = () -> property = routine("_routine", "0.1", persisted);
        Runnable onPostSaveReload = () -> onReload.run();
        Runnable onUnlock = () -> {};
        Runnable afterUnlock = () -> {};
        Runnable beforeLookup = () -> {};
        Property detachedReload;
        RoutineItem unlockItem;
        boolean saveEntered;
        boolean aliasLookups;
        String aliasLocation = "same";
        boolean noOpUnlock;
        boolean remoteLock;
        List<Property> independentReads;
        boolean statusFailure;
        boolean lookupFailure;
        boolean nullLockInfo;
        Function<RoutineItem, ERepositoryStatus> itemStatus = item -> status;
        Date lockDate;
        LockInfo lockOverride;
        final IProxyRepositoryFactory factory = proxy(IProxyRepositoryFactory.class, (method, args) -> switch (method) {
            case "getLastVersion" -> {
                beforeLookup.run();
                if (lookupFailure) {
                    lookupFailure = false;
                    throw new IllegalStateException("lookup interrupted");
                }
                Property view = aliasLookups ? routine(property.getId(), property.getVersion(), source()) : property;
                if (aliasLookups && !"same".equals(aliasLocation)) attach(view, aliasLocation);
                yield proxy(IRepositoryViewObject.class, (name, ignored) -> switch (name) {
                    case "getId" -> view.getId();
                    case "getProperty" -> view;
                    case "isDeleted" -> false;
                    default -> throw new AssertionError(name);
                });
            }
            case "getProject" -> owner;
            case "getStatus" -> {
                if (statusFailure) {
                    statusFailure = false;
                    throw new IllegalStateException("sensitive status error");
                }
                yield itemStatus.apply((RoutineItem) args[0]);
            }
            case "getLockInfo" -> {
                if (nullLockInfo) yield null;
                if (lockOverride != null) yield lockOverride;
                if (lockDate != null && "_routine".equals(((RoutineItem) args[0]).getProperty().getId())) {
                    yield new LockInfo(context.getUser().getLogin(), "studio", lockDate);
                }
                yield new LockInfo("", "", null);
            }
            case "getRepositoryContext" -> context;
            case "lock" -> {
                effects.add("lock");
                status = LOCK_BY_USER;
                lockDate = new Date();
                if (!remoteLock) {
                    var state = ((RoutineItem) args[0]).getState();
                    state.setLockDate(lockDate);
                    state.setLocker(context.getUser());
                    state.setLocked(true);
                }
                onLock.run();
                yield true;
            }
            case "save" -> {
                effects.add("save");
                saveEntered = true;
                equal(args[0], project);
                equal(args[1], item());
                onSave.run();
                yield null;
            }
            case "unlock" -> {
                effects.add("unlock");
                unlockItem = (RoutineItem) args[0];
                if (independentReads == null) equal(unlockItem, detachedReload == null ? item() : detachedReload.getItem());
                onUnlock.run();
                if (noOpUnlock) yield null;
                status = DEFAULT;
                lockDate = null;
                var state = ((RoutineItem) args[0]).getState();
                state.setLocked(false);
                state.setLockDate(null);
                state.setLocker(null);
                afterUnlock.run();
                yield null;
            }
            case "reload" -> {
                effects.add("reload");
                if (independentReads != null) {
                    var fresh = routine("_routine", "0.1", persisted);
                    independentReads.add(fresh);
                    yield fresh;
                }
                (saveEntered ? onPostSaveReload : onReload).run();
                yield detachedReload == null ? property : detachedReload;
            }
            default -> throw new AssertionError(method);
        });

        Fixture() {
            project.setTechnicalLabel("TEST_PROJECT");
            project.getEmfProject().setLanguage("java");
            owner.setTechnicalLabel("TEST_PROJECT");
            context.setUser(EMF.createUser());
            context.getUser().setLogin("routine-test@example.invalid");
        }

        private RoutineItem item() { return (RoutineItem) property.getItem(); }
        private String source() { return source(item()); }
        private static String source(RoutineItem item) { return new String(item.getContent().getInnerContent(), UTF_8); }

        private Map<String, Object> run(String line) throws Exception {
            return Json.map(Json.parse(StudioRoutine.dispatch(line, (dryRun, run) -> run.call(),
                () -> new StudioRoutine(factory, () -> project, () -> editors, refreshRequired))));
        }

        private Map<String, Object> runRead() throws Exception { return run("routineRead " + TARGET + "}"); }
        private Map<String, Object> runStatus() throws Exception { return run("routineStatus " + TARGET + "}"); }
        private Map<String, Object> runWrite(String fields) throws Exception { return run("routineWrite " + TARGET + fields + "}"); }

        private Map<String, Object> apply(Map<String, Object> pin, String source) throws Exception {
            return runWrite(",\"source\":" + quote(source) + ",\"dryRun\":false,\"confirm\":true,\"expectedRevision\":"
                + quote((String) pin.get("revision")));
        }
    }

    @FunctionalInterface
    private interface Answer { Object get(String method, Object[] args) throws Throwable; }

    private static <T> T proxy(Class<T> type, Answer answer) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type },
            (proxy, method, args) -> answer.get(method.getName(), args)));
    }

    private static String quote(String value) { return McpActivator.quote(value); }

    private static void error(Map<String, Object> response, String fragment) { error(response, fragment, false); }

    private static void error(Map<String, Object> response, String fragment, Object applied) {
        equal(response.get("ok"), false);
        equal(response.get("applied"), applied);
        if (!String.valueOf(response.get("error")).contains(fragment)) throw new AssertionError(response);
    }

    private static void equal(Object actual, Object expected) {
        if (!Objects.equals(actual, expected)) throw new AssertionError("expected " + expected + ", got " + actual);
    }
}
