# Case 1: Slurm rejects job at submit (jenkins-e2e + gfx1030).
# Usage: powershell -File scripts/e2e/run-submit-reject-gfx1030-test.ps1

$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\jenkins-api.ps1"

$cfg = Get-E2EConfig
$jenkins = Get-JenkinsSession -BaseUrl $cfg['JENKINS_URL']
$folder = $cfg['E2E_FOLDER']
$jobName = 'submit-reject-gfx1030-test'
$jobPath = ConvertTo-JobPath -JobFullName "$folder/$jobName"
$cloud = $cfg['SLURM_CLOUD_NAME']

$pipeline = Get-Content -Raw -LiteralPath "$PSScriptRoot\submit-reject-gfx1030-test.groovy"
$pipeline = $pipeline.Replace("cloud 'my-slurm-cloud'", "cloud '$cloud'")
$b64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($pipeline))

Write-Host "=== Create/update job $folder/$jobName ==="
$groovyJob = @"
import com.cloudbees.hudson.plugins.folder.Folder
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition
import org.jenkinsci.plugins.workflow.job.WorkflowJob
import java.util.Base64

def j = jenkins.model.Jenkins.get()
def folder = j.getItemByFullName('$folder')
if (folder == null) { return 'ERROR: folder not found' }
def job = folder.getItem('$jobName')
if (job == null) {
  job = folder.createProject(WorkflowJob.class, '$jobName')
}
def script = new String(Base64.decoder.decode('$b64'), 'UTF-8')
job.setDefinition(new CpsFlowDefinition(script, true))
job.save()
return job.fullName
"@
Invoke-JenkinsScript -Jenkins $jenkins -Groovy $groovyJob | Out-Null

Write-Host "=== Trigger build (expect submit rejection, build stays queued) ==="
$build = Start-JenkinsBuild -Jenkins $jenkins -JobPath $jobPath
$buildNum = $build.number
Write-Host "Build #$buildNum"

for ($i = 0; $i -lt 30; $i++) {
    $b = Get-BuildStatus -Jenkins $jenkins -JobPath $jobPath -BuildNumber $buildNum
    $slurm = Get-SlurmQueue -Cfg $cfg
    $tail = Get-BuildConsoleTail -Jenkins $jenkins -JobPath $jobPath -BuildNumber $buildNum -Lines 30
    Write-Host "`n===== poll $i $(Get-Date -Format HH:mm:ss) #$($b.number) building=$($b.building) result=$($b.result) ====="
    if ($slurm) { $slurm -split "`n" | ForEach-Object { Write-Host "  slurm: $_" } }
    else { Write-Host '  slurm: (none)' }
    $tail | ForEach-Object { Write-Host "  $_" }

    $console = (Get-BuildConsoleTail -Jenkins $jenkins -JobPath $jobPath -BuildNumber $buildNum -Lines 200) -join "`n"
    if ($b.building -and $console -match 'The build is still queued') {
        Invoke-WebRequest -Uri "$($jenkins.BaseUrl)/$jobPath/$buildNum/stop" -Method Post -Headers $jenkins.Headers -WebSession $jenkins.Session -UseBasicParsing | Out-Null
        Write-Host "PASS: submit was rejected and the build stayed queued (test build stopped)" -ForegroundColor Green
        exit 0
    }
    if (-not $b.building) {
        Write-Host "`n=== Result: $($b.result) ==="
        $console -split "`n" | ForEach-Object { Write-Host "  $_" }
        Write-Host "FAIL: the build ended; expected it to stay queued after the submit rejection" -ForegroundColor Red
        exit 1
    }
    Start-Sleep -Seconds 5
}

throw "Timeout waiting for build #$buildNum"
