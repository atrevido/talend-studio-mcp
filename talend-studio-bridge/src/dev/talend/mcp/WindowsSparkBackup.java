package dev.talend.mcp;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.UserPrincipal;
import java.util.Arrays;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

final class WindowsSparkBackup {
    private static final String DESIGN = "design.item";
    private static final String PROPERTIES = "locked.properties";
    private static final Pattern DRIVE_ROOT = Pattern.compile("[A-Za-z]:\\\\");
    private static final Pattern BACKUP_ID =
        Pattern.compile("graph-backup-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final int ATTESTED = 73;

    // Framework 4.8 presents a normalized DACL through File/Directory.GetAccessControl.
    // Check every represented ACE and meaningful grant, not the exact kernel ACL bytes.
    // A missing/null DACL is either still absent or represented by Everyone, which is not allowed.
    private static final String ATTEST_SCRIPT = """
        $ErrorActionPreference = 'Stop'
        try {
            if ($PSVersionTable.PSVersion.Major -ne 5 -or $PSVersionTable.PSVersion.Minor -ne 1) {
                throw 'Unsupported PowerShell'
            }
            $root = $env:TALEND_BACKUP_ROOT
            $id = $env:TALEND_BACKUP_ID
            $phase = $env:TALEND_BACKUP_PHASE
            if ($root -cnotmatch '\\A[A-Za-z]:\\\\' -or [IO.Path]::GetFullPath($root) -cne $root -or
                $id -cnotmatch '\\Agraph-backup-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\z' -or
                ($phase -cne 'preflight' -and $phase -cne 'empty')) {
                throw 'Unsupported backup input'
            }
            $drivePath = $root.Substring(0, 3)
            $drive = [IO.DriveInfo]::new($drivePath)
            if ($drive.DriveType -ne [IO.DriveType]::Fixed -or $drive.DriveFormat -cne 'NTFS') {
                throw 'Unsupported backup drive'
            }
            $identity = [Security.Principal.WindowsIdentity]::GetCurrent()
            try { $userSid = $identity.User.Value } finally { $identity.Dispose() }
            if ([string]::IsNullOrEmpty($userSid)) { throw 'No current user SID' }
            $allowedSids = @($userSid, 'S-1-5-18', 'S-1-5-32-544')
            $sections = [Security.AccessControl.AccessControlSections]::Owner -bor
                [Security.AccessControl.AccessControlSections]::Access

            function Assert-BackupObject($path, [bool]$directory, [bool]$requirePrivate) {
                $attributes = [IO.File]::GetAttributes($path)
                $unsupported = [IO.FileAttributes]::ReparsePoint -bor [IO.FileAttributes]::Device
                if (($attributes -band $unsupported) -ne 0 -or
                    $directory -ne (($attributes -band [IO.FileAttributes]::Directory) -ne 0)) {
                    throw 'Unsupported backup object'
                }
                if (-not $requirePrivate) { return }
                if ($directory) {
                    $security = [IO.Directory]::GetAccessControl($path, $sections)
                } else {
                    $security = [IO.File]::GetAccessControl($path, $sections)
                }
                $descriptor = [Security.AccessControl.RawSecurityDescriptor]::new(
                    $security.GetSecurityDescriptorBinaryForm(), 0)
                $dacl = $descriptor.DiscretionaryAcl
                if ($descriptor.Owner.Value -cne $userSid -or
                    -not $descriptor.ControlFlags.HasFlag([Security.AccessControl.ControlFlags]::DiscretionaryAclPresent) -or
                    $null -eq $dacl -or $dacl.Count -eq 0) {
                    throw 'Untrusted backup owner or DACL'
                }
                $effectiveUserAllow = $false
                foreach ($ace in $dacl) {
                    if ($ace -isnot [Security.AccessControl.CommonAce] -or
                        $ace.AceType -ne [Security.AccessControl.AceType]::AccessAllowed -or
                        $ace.IsCallback -or $ace.OpaqueLength -ne 0 -or
                        ([int]$ace.AceFlags -band 0xe0) -ne 0 -or
                        $allowedSids -cnotcontains $ace.SecurityIdentifier.Value) {
                        throw 'Untrusted backup ACE'
                    }
                    # Check inherited and inherit-only ACEs too; inherit-only is not an effective grant here.
                    if ($ace.SecurityIdentifier.Value -ceq $userSid -and $ace.AccessMask -ne 0 -and
                        -not $ace.AceFlags.HasFlag([Security.AccessControl.AceFlags]::InheritOnly)) {
                        $effectiveUserAllow = $true
                    }
                }
                if (-not $effectiveUserAllow) { throw 'No effective user grant' }
                if (-not $directory -and [IO.FileInfo]::new($path).Length -ne 0) { throw 'Backup is not empty' }
            }

            $parts = $root.Substring(3).Split([char]92)
            if ($parts.Length -lt 2) { throw 'No private backup parent' }
            $path = $drivePath
            Assert-BackupObject $path $true $false
            for ($i = 0; $i -lt $parts.Length; $i++) {
                $part = $parts[$i]
                if ([string]::IsNullOrEmpty($part) -or $part -match '[. ]\\z' -or
                    $part -match '\\A(?:CON|PRN|AUX|NUL|COM[1-9\\u00b9\\u00b2\\u00b3]|LPT[1-9\\u00b9\\u00b2\\u00b3]|CONIN\\$|CONOUT\\$)(?: *\\.| *\\z)') {
                    throw 'Unsupported backup path component'
                }
                $path = [IO.Path]::Combine($path, $part)
                Assert-BackupObject $path $true ($i -ge ($parts.Length - 2))
            }
            if ($phase -ceq 'empty') {
                $path = [IO.Path]::Combine($root, $id)
                Assert-BackupObject $path $true $true
                Assert-BackupObject ([IO.Path]::Combine($path, 'design.item')) $false $true
                Assert-BackupObject ([IO.Path]::Combine($path, 'locked.properties')) $false $true
            }
            exit 73
        } catch {
            exit 1
        }
        """;
    private static final String ENCODED_ATTEST_SCRIPT = Base64.getEncoder()
        .encodeToString(ATTEST_SCRIPT.getBytes(StandardCharsets.UTF_16LE));

    private WindowsSparkBackup() {}

    static final class Failure extends IOException {
        private static final long serialVersionUID = 1L;

        private Failure(String token) {
            super(token);
        }
    }

    @FunctionalInterface
    interface BeforeVerify {
        void run(Path directory) throws IOException;
    }

    static void write(Path root, String id, byte[] design, byte[] properties) throws IOException {
        write(root, id, design, properties, directory -> {});
    }

    static void write(Path root, String id, byte[] design, byte[] properties, BeforeVerify checkpoint)
            throws IOException {
        if (File.separatorChar != '\\') {
            throw new Failure("windows-backup-preflight");
        }
        try {
            if (Thread.currentThread().isInterrupted()) throw new Failure("windows-backup-interrupted");
            if (root == null || root.getFileSystem() != FileSystems.getDefault() || !absoluteDrivePath(root)
                    || root.getNameCount() < 2 || id == null || !BACKUP_ID.matcher(id).matches()
                    || design == null || properties == null || checkpoint == null) {
                throw new Failure("windows-backup-preflight");
            }
            // The local Windows process and its OS environment are trusted, never PATH or the backup tree.
            String systemRoot = System.getenv("SystemRoot");
            if (systemRoot == null) throw new Failure("windows-backup-launch");
            Path windows = Path.of(systemRoot);
            if (!absoluteDrivePath(windows) || windows.getNameCount() == 0) {
                throw new Failure("windows-backup-launch");
            }
            Path system32 = windows.resolve("System32");
            attest(system32, systemRoot, root, id, "preflight");

            var owner = Files.getOwner(root, NOFOLLOW_LINKS);
            var ownerOnly = List.of(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build());
            FileAttribute<List<AclEntry>> initialAcl = new FileAttribute<>() {
                @Override public String name() { return "acl:acl"; }
                @Override public List<AclEntry> value() { return ownerOnly; }
            };
            Path directory = Files.createDirectory(root.resolve(id), initialAcl);
            setFreshAcl(directory, owner, ownerOnly);
            Path designPath = directory.resolve(DESIGN);
            Path propertiesPath = directory.resolve(PROPERTIES);
            var options = Set.of(CREATE_NEW, WRITE, NOFOLLOW_LINKS);
            try (var designFile = FileChannel.open(designPath, options, initialAcl);
                 var propertiesFile = FileChannel.open(propertiesPath, options, initialAcl)) {
                setFreshAcl(designPath, owner, ownerOnly);
                setFreshAcl(propertiesPath, owner, ownerOnly);
                checkpoint.run(directory);
                attest(system32, systemRoot, root, id, "empty");
                if (designFile.size() != 0 || propertiesFile.size() != 0) throw new IOException();
                writeAndForce(designFile, design);
                writeAndForce(propertiesFile, properties);
                // Windows does not support forcing directories through FileChannel.
                verify(designPath, design);
                verify(propertiesPath, properties);
            }
        } catch (Failure e) {
            // Closing the channels can attach an unsanitized suppressed exception.
            throw new Failure(e.getMessage());
        } catch (IOException | IllegalArgumentException | UnsupportedOperationException | SecurityException e) {
            // Do not leak process diagnostics, paths or snapshot content; never fall back to another writer.
            throw new Failure(Thread.currentThread().isInterrupted()
                ? "windows-backup-interrupted" : "windows-backup-io");
        }
    }

    private static void setFreshAcl(Path path, UserPrincipal owner, List<AclEntry> ownerOnly) throws IOException {
        var view = Files.getFileAttributeView(path, AclFileAttributeView.class, NOFOLLOW_LINKS);
        if (view == null) throw new IOException();
        // The token's default owner can be Administrators even with an explicit initial ACL.
        if (!owner.equals(view.getOwner())) view.setOwner(owner);
        view.setAcl(ownerOnly);
    }

    private static boolean absoluteDrivePath(Path path) {
        return path.isAbsolute() && DRIVE_ROOT.matcher(path.getRoot().toString()).matches()
            && path.equals(path.normalize());
    }

    private static void attest(Path system32, String systemRoot, Path root, String id, String phase)
            throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new Failure("windows-backup-interrupted");
        Path executable = system32.resolve("WindowsPowerShell").resolve("v1.0").resolve("powershell.exe");
        var builder = new ProcessBuilder(executable.toString(), "-NoLogo", "-NoProfile", "-NonInteractive",
            "-EncodedCommand", ENCODED_ATTEST_SCRIPT)
            .directory(system32.toFile())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD);
        var environment = builder.environment();
        environment.clear();
        environment.put("SystemRoot", systemRoot);
        environment.put("TALEND_BACKUP_ROOT", root.toString());
        environment.put("TALEND_BACKUP_ID", id);
        environment.put("TALEND_BACKUP_PHASE", phase);

        Process process;
        try {
            process = builder.start();
        } catch (IOException | RuntimeException e) {
            throw new Failure("windows-backup-launch");
        }
        boolean accepted = false;
        try {
            process.getOutputStream().close();
            boolean finished = process.waitFor(15, SECONDS);
            if (Thread.currentThread().isInterrupted()) throw new Failure("windows-backup-interrupted");
            if (!finished) throw new Failure("windows-backup-timeout");
            if (process.exitValue() != ATTESTED) {
                throw new Failure("preflight".equals(phase) ? "windows-backup-preflight" : "windows-backup-empty");
            }
            accepted = true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Failure("windows-backup-interrupted");
        } finally {
            if (!accepted) destroyAndReap(process);
        }
    }

    private static void destroyAndReap(Process process) throws Failure {
        boolean interrupted = Thread.interrupted();
        try {
            process.destroyForcibly();
            long deadline = System.nanoTime() + SECONDS.toNanos(2);
            for (long remaining; (remaining = deadline - System.nanoTime()) > 0;) {
                try {
                    if (process.waitFor(remaining, NANOSECONDS)) return;
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            throw new Failure("windows-backup-cleanup");
        } catch (RuntimeException e) {
            throw new Failure("windows-backup-cleanup");
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static void writeAndForce(FileChannel output, byte[] bytes) throws IOException {
        ByteBuffer data = ByteBuffer.wrap(bytes);
        while (data.hasRemaining()) output.write(data);
        output.force(true);
    }

    private static void verify(Path path, byte[] expected) throws IOException {
        try (var input = Channels.newInputStream(FileChannel.open(path, READ, NOFOLLOW_LINKS))) {
            if (!Arrays.equals(expected, input.readNBytes(expected.length)) || input.read() != -1) {
                throw new IOException();
            }
        }
    }
}
