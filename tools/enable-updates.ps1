$ErrorActionPreference = 'Stop'
$local = Join-Path $PSScriptRoot '../.runtime'
$config = Get-Content -LiteralPath "$local/update-config.json" -Raw | ConvertFrom-Json
$base = (Get-Content -LiteralPath "$local/api-base.txt" -Raw).Trim().TrimEnd('/')
$stage = (Get-Content -LiteralPath "$local/update-stage.txt" -Raw).Trim()
if ($base -notmatch '^https://[a-zA-Z0-9.-]+(:[0-9]+)?(/brief)?$' -or
    $stage -notmatch '^brief-upload-[0-9]+-[0-9a-f]{12}$') { throw 'Invalid deployment configuration' }
$prefix = ([uri]$base).AbsolutePath.TrimEnd('/')
$site = '/etc/nginx/snippets/brief.conf'
$setup = (Get-FileHash "$PSScriptRoot/enable_updates.py" -Algorithm SHA256).Hash.ToLowerInvariant()
$activate = (Get-FileHash "$PSScriptRoot/activate_update.py" -Algorithm SHA256).Hash.ToLowerInvariant()
$command = "cd $stage && echo '$setup  enable_updates.py' | sha256sum -c - && echo '$activate  activate_update.py' | sha256sum -c - && sudo python3 -I enable_updates.py $site '$prefix' && python3 activate_update.py $base"
ssh -tt -o StrictHostKeyChecking=yes -i $config.key $config.host $command
if ($LASTEXITCODE -ne 0) { throw 'Setup or publication failed. Check the SSH output.' }
$health = Invoke-RestMethod "$base/api/v1/health"
if ($health.service -ne 'brief' -or $health.status -ne 'ok') { throw 'Health check failed' }
$response = Invoke-WebRequest -UseBasicParsing -Uri "$base/api/v1/app/version"
[Text.Encoding]::UTF8.GetString($response.RawContentStream.ToArray()) | ConvertFrom-Json
