# Windows shell setup

The commands in these notes are written for **PowerShell 7** (`pwsh`) with the
real `kubectl.exe`.

## kubectl: use the executable, not a profile function

`kubectl` used to be a function in the Windows PowerShell 5.1 profile
(`Documents\WindowsPowerShell\Microsoft.PowerShell_profile.ps1`):

```powershell
function kubectl { C:\Tools\minikube\minikube.exe kubectl -- @args }
```

It caused two problems:

- **Pipes into kubectl hang.** A function receives piped data in `$input`, and this
  one never passed it on. `... | kubectl apply -f -` then waits for console input.
- **A bare `--` disappears.** `kubectl exec <pod> -- <command>` failed with
  `exec [POD] [COMMAND] is not supported anymore`; the workaround was `'--'`.

A function takes precedence over an `.exe` of the same name, so it hid the real
kubectl. Removed; now `kubectl` resolves to Docker Desktop's
`C:\Program Files\Docker\Docker\resources\bin\kubectl.exe`, using the minikube
context. A client one minor version apart from the cluster is supported
(e.g. client 1.36, server 1.35).

Check: `Get-Command kubectl` shows `Application` and the Docker path.

## PowerShell 7 instead of Windows PowerShell 5.1

5.1 (`powershell.exe`, in `C:\Windows\System32\WindowsPowerShell\v1.0\`) is the
old built-in version; 7 (`pwsh.exe`) is installed separately (here from the
Microsoft Store, `%LOCALAPPDATA%\Microsoft\WindowsApps\pwsh.exe`). The two live
side by side; 5.1 can't be replaced.

Traps in 5.1 that matter here:

- Piping text between programs converts it to ASCII by default: `ä/ö/ü` in a realm
  file would arrive as `?`.
- `>` writes UTF-16 files, which many tools can't read.

PowerShell 7 uses UTF-8 for both.

Each version has its own profile:

- 5.1: `Documents\WindowsPowerShell\Microsoft.PowerShell_profile.ps1`
- 7: `Documents\PowerShell\Microsoft.PowerShell_profile.ps1`

### Make PowerShell 7 the default in Windows Terminal

Windows Terminal already has a profile for it, named **PowerShell** (the one named
**Windows PowerShell** is 5.1):

1. Windows Terminal → Settings (`Ctrl+,`) → Startup → Default profile → **PowerShell**.
2. Optional: Profiles → Windows PowerShell → "Hide profile from dropdown".
3. Save, open a new tab, check: `$PSVersionTable.PSVersion` shows 7.x.

Better than changing the command line of the "Windows PowerShell" profile to
`pwsh.exe`: the name would then lie about what runs.

Other places that start a shell (e.g. the VS Code / IntelliJ terminal) have their
own setting for it.
