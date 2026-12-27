# Installs (or with -Uninstall removes) the DisplaySwarm display driver. Run
# elevated from the build's out folder. Same signing as the USB driver: a
# one-off self-signed certificate whose private key is destroyed after signing;
# its public part is trusted in the machine's Root and TrustedPublisher stores.
# The driver runs in user mode, so Windows test mode is not needed.
param([switch]$Uninstall, [string]$LogFile)
$ErrorActionPreference = 'Stop'
$Subject = 'CN=DisplaySwarm display driver (key destroyed after signing)'
$Inf = 'displayswarm-idd.inf'
$Ctl = Join-Path $PSScriptRoot 'displayswarm-idd-ctl.exe'
if ($LogFile) { Start-Transcript -Path $LogFile -Force | Out-Null }

function Remove-Certs([string]$Except) {
    foreach ($store in 'Root', 'TrustedPublisher') {
        Get-ChildItem "Cert:\LocalMachine\$store" | Where-Object { $_.Subject -eq $Subject -and $_.Thumbprint -ne $Except } |
            ForEach-Object { Remove-Item $_.PSPath -Force; "removed certificate $($_.Thumbprint) from $store" }
    }
}
function Remove-Everything {
    & $Ctl uninstall
    # Found by its INF in the driver store, not by pnputil's translated text.
    Get-ChildItem "$env:windir\INF\oem*.inf" | Where-Object { Select-String -Path $_ -Pattern 'Root\\DisplaySwarmIdd' -Quiet } |
        ForEach-Object { pnputil /delete-driver $_.Name /uninstall /force }
    Remove-Certs
}

$code = 0
try {
    $me = [Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()
    if (-not $me.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) { throw 'must run as administrator' }
    if ($Uninstall) {
        Remove-Everything
        'uninstalled'
    } else {
        $work = Join-Path $env:ProgramData ('displayswarm-idd-' + [guid]::NewGuid())
        New-Item -ItemType Directory $work | Out-Null
        # Only administrators may write here while the package is signed and installed.
        icacls $work /inheritance:r /grant '*S-1-5-32-544:(OI)(CI)F' '*S-1-5-18:(OI)(CI)F' | Out-Null
        if ($LASTEXITCODE) { throw 'could not protect the work folder' }
        try {
            Copy-Item (Join-Path $PSScriptRoot $Inf), (Join-Path $PSScriptRoot 'displayswarm-idd.dll') $work
            $cert = New-SelfSignedCertificate -Type CodeSigningCert -Subject $Subject -KeyAlgorithm RSA -KeyLength 3072 `
                -HashAlgorithm SHA256 -KeyExportPolicy NonExportable -NotAfter (Get-Date).AddYears(10) -CertStoreLocation Cert:\CurrentUser\My
            try {
                $cer = Join-Path $env:TEMP "$($cert.Thumbprint).cer"
                Export-Certificate -Cert $cert -FilePath $cer | Out-Null
                foreach ($store in 'Root', 'TrustedPublisher') { Import-Certificate $cer -CertStoreLocation "Cert:\LocalMachine\$store" | Out-Null }
                Remove-Item $cer
                # The DLL first: the catalog holds the hash of the signed file.
                $dll = Set-AuthenticodeSignature "$work\displayswarm-idd.dll" -Certificate $cert -HashAlgorithm SHA256
                New-FileCatalog -Path "$work\$Inf", "$work\displayswarm-idd.dll" -CatalogFilePath "$work\displayswarm-idd.cat" -CatalogVersion 2 | Out-Null
                $cat = Set-AuthenticodeSignature "$work\displayswarm-idd.cat" -Certificate $cert -HashAlgorithm SHA256
                if ($dll.Status -ne 'Valid' -or $cat.Status -ne 'Valid') { throw "signing failed: $($dll.StatusMessage) / $($cat.StatusMessage)" }
            } finally {
                Remove-Item "Cert:\CurrentUser\My\$($cert.Thumbprint)" -DeleteKey -Force
            }
            & $Ctl install "$work\$Inf"
            if ($LASTEXITCODE) { throw 'the driver was not installed' }
            Remove-Certs -Except $cert.Thumbprint  # those of earlier versions
        } catch {
            "undoing: $_"
            Remove-Everything
            throw
        } finally {
            Remove-Item $work -Recurse -Force -ErrorAction SilentlyContinue
        }
        'installed'
    }
} catch {
    "ERROR: $_"
    $code = 1
}
if ($LogFile) { Stop-Transcript | Out-Null }
exit $code
