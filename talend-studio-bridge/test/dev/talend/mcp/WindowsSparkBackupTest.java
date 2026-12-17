package dev.talend.mcp;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

public final class WindowsSparkBackupTest {
    private static final byte[] DESIGN = {0, 10, 13, (byte) 0xff, 42};
    private static final byte[] PROPERTIES = {(byte) 0x80, 13, 10, 0, 35, 92};
    private static final List<String> BACKUP_FILES = List.of("design.item", "locked.properties");

    public static void main(String[] args) throws IOException {
        if (!System.getProperty("os.name").startsWith("Windows")) {
            System.out.println("WindowsSparkBackupTest skipped: requires Windows NTFS");
            return;
        }
        String temp = System.getenv("RUNNER_TEMP");
        check(temp != null && !temp.isBlank(), "Set RUNNER_TEMP to a local NTFS temp directory");
        Path runnerTemp = Path.of(temp).toRealPath();
        check(!runnerTemp.toString().startsWith("\\\\")
            && Files.getFileStore(runnerTemp).type().equalsIgnoreCase("NTFS"), "RUNNER_TEMP must be local NTFS");
        Path base = runnerTemp.resolve("spark-backup-test-" + UUID.randomUUID());
        powerShell("create private test base", base, null, "New-TestDirectory $p; Assert-Private $p");
        try (var fixture = new Fixture(base)) {
            run(fixture.base());
        }
        System.out.println("WindowsSparkBackupTest passed");
    }

    private static void run(Path base) throws IOException {
        // Apostrophes are valid on Windows; ASCII double quotes are not valid in a filename.
        Path root = base.resolve("parent d'été").resolve("root '备份'");
        powerShell("create safe parent and root", root, null, """
            New-TestDirectory $parent
            New-TestDirectory $p
            Assert-Private $parent
            Assert-Private $p
            """);
        String id = backupId();
        boolean[] checkpointPassed = {false};
        WindowsSparkBackup.write(root, id, DESIGN.clone(), PROPERTIES.clone(),
            directory -> checkpointPassed[0] = inspectBeforeWrite(directory));
        check(checkpointPassed[0], "Independent Windows backup checkpoint failed");
        Path backup = root.resolve(id);
        checkBackup(root, backup);
        powerShell("inspect backup directory and file DACLs", backup, null, """
            Assert-Private $p
            Assert-Private ([IO.Path]::Combine($p, 'design.item'))
            Assert-Private ([IO.Path]::Combine($p, 'locked.properties'))
            """);
        expectRefusal("existing backup ID", root, id);
        checkBackup(root, backup);
        rejectAclChangeBeforeWrite(root);

        rejectEmpty(base.resolve("unsafe-parent/root"), "unexpected explicit parent ACE", """
            New-TestDirectory $parent '(A;;FR;;;WD)'
            New-TestDirectory $p
            Assert-EveryoneRead $parent $false
            Assert-Private $p
            """);
        rejectEmpty(base.resolve("unsafe-root/root"), "unexpected explicit root ACE", """
            New-TestDirectory $parent
            New-TestDirectory $p '(A;;FR;;;WD)'
            Assert-Private $parent
            Assert-EveryoneRead $p $false
            """);
        rejectEmpty(base.resolve("inheritance/parent/root"), "unexpected inherited parent ACE", """
            New-TestDirectory ([IO.Path]::GetDirectoryName($parent)) '(A;OICI;FR;;;WD)'
            [void][IO.Directory]::CreateDirectory($parent)
            $acl = [IO.Directory]::GetAccessControl($parent)
            $acl.SetOwner([System.Security.Principal.SecurityIdentifier]::new($userSid))
            [IO.Directory]::SetAccessControl($parent, $acl)
            New-TestDirectory $p
            Assert-EveryoneRead $parent $true
            Assert-Private $p
            """);
        rejectEmpty(base.resolve("owner-parent/root"), "unexpected parent owner", """
            New-TestDirectory $parent '' $adminsSid
            New-TestDirectory $p
            Assert-Private $p
            """);
        rejectEmpty(base.resolve("owner-root/root"), "unexpected root owner", """
            New-TestDirectory $parent
            New-TestDirectory $p '' $adminsSid
            Assert-Private $parent
            """);

        Path rootLink = base.resolve("root-junction");
        Path parentLink = base.resolve("parent-junction");
        Path target = base.resolve("actual-parent").resolve("actual-root");
        powerShell("create real root and parent junctions", target, base, """
            New-TestDirectory $parent
            New-TestDirectory $p
            foreach ($pair in @(@('root-junction', $p), @('parent-junction', $parent))) {
                $link = [IO.Path]::Combine($q, $pair[0])
                [void](New-Item -ItemType Junction -Path $link -Target $pair[1])
                if (-not ([IO.File]::GetAttributes($link) -band [IO.FileAttributes]::ReparsePoint)) {
                    throw ('Expected a junction: ' + $link)
                }
            }
            """);
        for (Path alias : List.of(rootLink, parentLink.resolve(target.getFileName()))) {
            check(Files.isSameFile(alias, target), "Junction fixture does not reference test target: " + alias);
            expectRefusal("junction at root or parent (" + alias + ")", alias, backupId());
            check(entries(target).isEmpty(), "Junction target was modified: " + target);
        }
    }

    private static void checkBackup(Path root, Path backup) throws IOException {
        check(entries(root).equals(List.of(backup.getFileName().toString())), "Wrong backup directory layout");
        check(Files.isDirectory(backup, NOFOLLOW_LINKS), "Backup is not a directory");
        check(entries(backup).equals(BACKUP_FILES), "Wrong backup file layout");
        checkBytes(backup.resolve("design.item"), DESIGN);
        checkBytes(backup.resolve("locked.properties"), PROPERTIES);
    }

    private static void checkBytes(Path path, byte[] expected) throws IOException {
        check(Files.isRegularFile(path, NOFOLLOW_LINKS), "Not a regular backup file: " + path);
        check(Arrays.equals(Files.readAllBytes(path), expected), "Wrong persisted bytes: " + path);
    }

    private static boolean inspectBeforeWrite(Path directory) {
        for (String name : BACKUP_FILES) {
            Path file = directory.resolve(name);
            System.out.printf("backup-checkpoint %s readable=%b writable=%b%n",
                name, Files.isReadable(file), Files.isWritable(file));
        }
        try {
            powerShell("inspect backup checkpoint", directory, null, """
                function Owner-Kind($sid) {
                    if ($sid -eq $userSid) { return 'current-user' }
                    if ($sid -eq $adminsSid) { return 'builtin-administrators' }
                    if ($sid -eq 'S-1-5-18') { return 'system' }
                    return 'other'
                }
                $identity = [System.Security.Principal.WindowsIdentity]::GetCurrent()
                try { $defaultOwner = Owner-Kind $identity.Owner.Value } catch { $defaultOwner = 'unreadable' }
                finally { $identity.Dispose() }
                Write-Output ('backup-checkpoint token-default-owner=' + $defaultOwner)
                $passed = $true
                foreach ($name in @('directory', 'design.item', 'locked.properties')) {
                    $path = $p
                    $length = 'not-applicable'
                    if ($name -ne 'directory') {
                        $path = [IO.Path]::Combine($p, $name)
                        try {
                            if ([IO.FileInfo]::new($path).Length -eq 0) { $length = 'zero' }
                            else { $length = 'nonzero' }
                        } catch { $length = 'unreadable' }
                    }
                    $owner = 'unreadable'
                    $userGrant = 'unknown'
                    try {
                        $sd = Read-Descriptor $path
                        $owner = Owner-Kind $sd.Owner.Value
                        $userGrant = 'missing'
                        foreach ($ace in $sd.DiscretionaryAcl) {
                            if ($ace.AceType -eq [System.Security.AccessControl.AceType]::AccessAllowed -and
                                $ace.SecurityIdentifier.Value -eq $userSid -and $ace.AccessMask -ne 0 -and
                                -not ($ace.AceFlags -band [System.Security.AccessControl.AceFlags]::InheritOnly)) {
                                $userGrant = 'present'
                                break
                            }
                        }
                    } catch {}
                    try { Assert-Private $path; $privacy = 'private' } catch { $privacy = 'rejected' }
                    Write-Output ('backup-checkpoint {0} owner={1} dacl={2} user-grant={3} length={4}' -f
                        $name, $owner, $privacy, $userGrant, $length)
                    if ($owner -ne 'current-user' -or $privacy -ne 'private' -or
                        $userGrant -ne 'present' -or ($name -ne 'directory' -and $length -ne 'zero')) { $passed = $false }
                }
                if (-not $passed) { exit 1 }
                """);
            return true;
        } catch (IOException failure) {
            // Preserve the production check and its failure code; do not print fixture exception text.
            System.out.println("backup-checkpoint independent-check=failed");
            return false;
        }
    }

    private static void rejectAclChangeBeforeWrite(Path root) throws IOException {
        String id = backupId();
        Path backup = root.resolve(id);
        boolean[] checkpointCompleted = {false};
        try {
            WindowsSparkBackup.write(root, id, DESIGN.clone(), PROPERTIES.clone(), directory -> {
                check(!checkpointCompleted[0] && directory.equals(backup), "Unexpected ACL checkpoint");
                checkEmptyBackup(directory);
                powerShell("grant read only on the synthetic empty properties file",
                    directory.resolve("locked.properties"), null, """
                    Assert-Private $p
                    if ([IO.FileInfo]::new($p).Length -ne 0) { throw 'ACL fixture file is not empty' }
                    $acl = [IO.File]::GetAccessControl($p)
                    $rule = [System.Security.AccessControl.FileSystemAccessRule]::new(
                        [System.Security.Principal.SecurityIdentifier]::new('S-1-1-0'),
                        [System.Security.AccessControl.FileSystemRights]::Read,
                        [System.Security.AccessControl.AccessControlType]::Allow)
                    $acl.AddAccessRule($rule)
                    [IO.File]::SetAccessControl($p, $acl)
                    Assert-EveryoneRead $p $false
                    """);
                checkpointCompleted[0] = true;
            });
            throw new AssertionError("Expected IOException after ACL changed at checkpoint");
        } catch (IOException refusal) {
            if (!checkpointCompleted[0]) throw new AssertionError("ACL checkpoint did not complete", refusal);
            check("windows-backup-empty".equals(refusal.getMessage()), "Wrong second-check failure: " + refusal);
        }
        checkEmptyBackup(backup);
    }

    private static void checkEmptyBackup(Path directory) throws IOException {
        check(Files.isDirectory(directory, NOFOLLOW_LINKS), "Not a backup directory: " + directory);
        check(entries(directory).equals(BACKUP_FILES), "Expected both backup files at ACL checkpoint");
        for (String name : BACKUP_FILES) {
            Path file = directory.resolve(name);
            check(Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) == 0,
                "Expected a zero-byte regular backup file: " + file);
        }
    }

    private static void rejectEmpty(Path root, String scenario, String setup) throws IOException {
        powerShell("fixture for " + scenario, root, null, setup);
        check(entries(root).isEmpty(), "Rejection fixture is not empty: " + scenario);
        expectRefusal(scenario, root, backupId());
        check(entries(root).isEmpty(), "Refusal left files behind: " + scenario);
    }

    private static void expectRefusal(String scenario, Path root, String id) {
        try {
            WindowsSparkBackup.write(root, id, new byte[] {1}, new byte[] {2});
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Expected IOException for " + scenario);
    }

    private static String backupId() {
        return "graph-backup-" + UUID.randomUUID();
    }

    private static List<String> entries(Path directory) throws IOException {
        try (var files = Files.list(directory)) {
            return files.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private record Fixture(Path base) implements AutoCloseable {
        @Override public void close() throws IOException {
            powerShell("clean up synthetic tree without following junctions", base, null, """
                function Remove-TestEntry($path) {
                    $attributes = [IO.File]::GetAttributes($path)
                    if ($attributes -band [IO.FileAttributes]::Directory) {
                        if (-not ($attributes -band [IO.FileAttributes]::ReparsePoint)) {
                            foreach ($entry in [IO.Directory]::GetFileSystemEntries($path)) { Remove-TestEntry $entry }
                        }
                        [IO.Directory]::Delete($path, $false)
                    } else { [IO.File]::Delete($path) }
                }
                Remove-TestEntry $p
                """);
        }
    }

    // Inspect the .NET-presented DACL, including inherited ACEs, independently of the Java implementation.
    private static final String FIXTURE_COMMANDS = """
        $ErrorActionPreference = 'Stop'
        $p = $env:TALEND_BACKUP_TEST_PATH
        $q = $env:TALEND_BACKUP_TEST_OTHER_PATH
        $parent = [IO.Path]::GetDirectoryName($p)
        $userSid = [System.Security.Principal.WindowsIdentity]::GetCurrent().User.Value
        $adminsSid = 'S-1-5-32-544'
        function Read-Descriptor($path) {
            $attributes = [IO.File]::GetAttributes($path)
            if ($attributes -band [IO.FileAttributes]::ReparsePoint) { throw ('Unexpected reparse point: ' + $path) }
            if ($attributes -band [IO.FileAttributes]::Directory) {
                $acl = [IO.Directory]::GetAccessControl($path)
            } else { $acl = [IO.File]::GetAccessControl($path) }
            return [System.Security.AccessControl.RawSecurityDescriptor]::new($acl.GetSecurityDescriptorBinaryForm(), 0)
        }
        function New-TestDirectory($path, $extra = '', $owner = $userSid) {
            if (Test-Path -LiteralPath $path) { throw ('Fixture already exists: ' + $path) }
            $security = [System.Security.AccessControl.DirectorySecurity]::new()
            $security.SetSecurityDescriptorSddlForm(('O:{0}D:P(A;OICI;FA;;;{1})(A;OICI;FA;;;SY)(A;OICI;FA;;;BA){2}' -f $owner, $userSid, $extra))
            [void][IO.Directory]::CreateDirectory($path, $security)
            $sd = Read-Descriptor $path
            if ($sd.Owner.Value -ne $owner -or -not ($sd.ControlFlags -band [System.Security.AccessControl.ControlFlags]::DiscretionaryAclProtected)) {
                throw ('Fixture owner or DACL protection was not applied: ' + $path)
            }
        }
        function Assert-Private($path) {
            $sd = Read-Descriptor $path
            $allowed = @($userSid, 'S-1-5-18', $adminsSid)
            if ($allowed -notcontains $sd.Owner.Value) { throw ('Unexpected owner on: ' + $path) }
            if (-not ($sd.ControlFlags -band [System.Security.AccessControl.ControlFlags]::DiscretionaryAclPresent) -or
                $null -eq $sd.DiscretionaryAcl -or $sd.DiscretionaryAcl.Count -eq 0) {
                throw ('Missing private DACL: ' + $path)
            }
            foreach ($ace in $sd.DiscretionaryAcl) {
                if ($ace.AceType -ne [System.Security.AccessControl.AceType]::AccessAllowed -or
                    $allowed -notcontains $ace.SecurityIdentifier.Value) { throw ('Unexpected ACE on: ' + $path) }
            }
        }
        function Assert-EveryoneRead($path, $inherited) {
            $sd = Read-Descriptor $path
            if ($sd.Owner.Value -ne $userSid) { throw ('Wrong owner in unsafe ACL fixture: ' + $path) }
            foreach ($ace in $sd.DiscretionaryAcl) {
                if ($ace.AceType -eq [System.Security.AccessControl.AceType]::AccessAllowed -and
                    $ace.SecurityIdentifier.Value -eq 'S-1-1-0' -and $ace.IsInherited -eq $inherited -and
                    ($ace.AccessMask -band 1) -and -not ($ace.AceFlags -band [System.Security.AccessControl.AceFlags]::InheritOnly)) { return }
            }
            throw ('Expected effective Everyone ReadData/ListDirectory ACE on: ' + $path)
        }
        """;

    private static void powerShell(String phase, Path path, Path otherPath, String script) throws IOException {
        // Static command text only; Unicode and quote characters in paths never enter the script source.
        Path executable = Path.of(System.getenv("SystemRoot"), "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
        var builder = new ProcessBuilder(executable.toString(), "-NoLogo", "-NoProfile", "-NonInteractive",
            "-Command", FIXTURE_COMMANDS + script).inheritIO();
        builder.environment().put("TALEND_BACKUP_TEST_PATH", path.toString());
        if (otherPath != null) builder.environment().put("TALEND_BACKUP_TEST_OTHER_PATH", otherPath.toString());
        Process process = builder.start();
        try {
            if (!process.waitFor(60, TimeUnit.SECONDS)) throw new IOException("PowerShell timed out: " + phase);
            if (process.exitValue() != 0) throw new IOException("PowerShell exit " + process.exitValue() + ": " + phase);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted: " + phase, error);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
