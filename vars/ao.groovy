#!/usr/bin/env groovy
/*
 * ao-jenkins-shared-library - Jenkins shared library for all AO-supported Jenkins Pipelines.
 * Copyright (C) 2026  AO Industries, Inc.
 *     support@aoindustries.com
 *     7262 Bull Pen Cir
 *     Mobile, AL 36695
 *
 * This file is part of ao-jenkins-shared-library.
 *
 * ao-jenkins-shared-library is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * ao-jenkins-shared-library is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with ao-jenkins-shared-library.  If not, see <https://www.gnu.org/licenses/>.
 */

import groovy.transform.Field
import hudson.model.ParametersAction
import hudson.model.BooleanParameterValue
import hudson.model.StringParameterValue
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap

class Parameters {
  static final String BuildPriority_description = """Specify the priority of this build.
Must be between 1 and 30, with lower values built first.
Defaults to project's depth in the upstream project graph."""

  static final String abortOnUnreadyDependency_description = """Aborts the build when any dependency is queued, building, or unsuccessful.
Defaults to true and will typically only be false to push a new version of a project out immediately.
May also want to set BuildPriority to \"1\" to put at the top of the build queue."""

  static final String ossindexEnabled_description = """Performs OSS Index dependency audit during the build.
When enabled, the build will fail if any vulnerable dependencies are detected.
Defaults to true and will typically only be false to push a new version of a project out immediately after administrative review."""

  static final String requireLastBuild_description = """Is the last build required for the zip-timestamp-merge Ant task?
Defaults to true and will typically only be false for either the first build
or any build that adds or removes build artifacts."""

  static final String mavenDebug_description = """Enables Maven -X debug output.
Defaults to false and will typically only be true when debugging the build process itself."""

  static final List<String> sonarQubeAnalysis_choices = ['Auto', 'Force', 'Skip'].asImmutable()

  static final List<String> sonarQubeAnalysis_choices_disabled = ['Skip (SonarQube Disabled)'].asImmutable()

  static final String sonarQubeAnalysis_description = """Selects whether to perform the SonarQube analysis.
'Auto' to perform the analysis when a file has changed or when it has been at least six days since the last analysis.
'Force' to perform the analysis even when it would not be done with 'Auto'.
'Skip' to not perform the analysis."""
}

/*
 * It is difficult to differentiate the cause of status ABORTED.  It can be a normal status when caused by a
 * dependency build still in-progress.  Or it can be an unexpected status when caused by a timeout.  In the former
 * cause, the build will be started again automatically by the upstream project.  In the latter case, the build
 * must be manually restarted.  Without being able to distinguish, it is less clear when the build system is not
 * making progress (all jobs can be in ABORTED state), and it is tedious to find which builds to start manually.
 *
 * This pipeline-level timeout does not convert status from ABORTED to FAILURE and should be a higher than the sum
 * of all individual per-steps timeouts below, and thus is never expected to be reached, but remains as a fallback.
 *
 * Individual "steps" blocks below perform timeouts within catch blocks to convert status ABORTED to FAILURE.
 * See https://devops.stackexchange.com/a/9692
 */
class Timeouts {
  static final String TIMEOUT_UNIT = 'MINUTES'

  // Individual steps
  static final int CHECK_READY_STEPS_TIMEOUT          = 15
  static final int CODE_POLICY_CHECK_STEPS_TIMEOUT    = 15
  static final int WORKAROUND_GIT_27287_STEPS_TIMEOUT = 15
  static final int CHECKOUT_SCM_STEPS_TIMEOUT         = 15
  static final int BUILD_STEPS_TIMEOUT                = 60
  static final int TEST_STEPS_TIMEOUT                 = 60
  static final int DEPLOY_STEPS_TIMEOUT               = 60
  static final int SONARQUBE_ANALYSIS_STEPS_TIMEOUT   = 15
  static final int QUALITY_GATE_STEPS_TIMEOUT         = 60
  static final int ANALYSIS_STEPS_TIMEOUT             = 15
  static final int AUDIT_RELEASE_BRANCH_STEPS_TIMEOUT = 15

  // Total pipeline is sum of steps with an extra half-hour cushion
  static final int PIPELINE_TIMEOUT = (
    30 + // Cushion
    CHECK_READY_STEPS_TIMEOUT +
    CODE_POLICY_CHECK_STEPS_TIMEOUT +
    WORKAROUND_GIT_27287_STEPS_TIMEOUT +
    CHECKOUT_SCM_STEPS_TIMEOUT +
    BUILD_STEPS_TIMEOUT +
    TEST_STEPS_TIMEOUT +
    DEPLOY_STEPS_TIMEOUT +
    SONARQUBE_ANALYSIS_STEPS_TIMEOUT +
    QUALITY_GATE_STEPS_TIMEOUT +
    ANALYSIS_STEPS_TIMEOUT +
    AUDIT_RELEASE_BRANCH_STEPS_TIMEOUT
  )
}

/**
 * Constants used internally within ao.groovy.
 */
class Constants {

  /**
   * The name used for parameter holding the boolean if SonarQube enabled.
   * Is stored even when the analysis itself is not performed.
   */
  static final String SONAR_ENABLED = 'SONAR_ENABLED'

  /**
   * The name used for parameter holding the git commit of the SonarQube analysis.
   */
  static final String SONAR_GIT_COMMIT = 'SONAR_GIT_COMMIT'

  /**
   * The name used for parameter holding the time at the beginning of the SonarQube analysis.
   */
  static final String SONAR_ANALYSIS_TIME = 'SONAR_ANALYSIS_TIME'

  /**
   * The name used for parameter holding the value of global environment variable SONAR_ANALYZE_NOW_REASON
   * at the time of the SonarQube analysis.  When the current environment variable value does not
   * match that of the last analysis, the analysis will be performed regardless of git commit or
   * last analysis time.
   */
  static final String SONAR_ANALYZE_NOW_REASON = 'SONAR_ANALYZE_NOW_REASON'

  /**
   * The number of days to perform SonarQube analysis even when no files changed and it is Monday.
   * Six days selected so can analyze routinely on early Monday mornings, then only do as-needed during the following weekdays.
   */
  static final int SONAR_REANALYZE_DAYS_MONDAY = 6

  /**
   * The number of days to perform SonarQube analysis even when no files changed regardless of the day of the week.
   * This is in case the Monday analysis was missed.
   */
  static final int SONAR_REANALYZE_DAYS = 8

  /**
   * The lock label prefix used to limit stage concurrency.  This limit is applied within the inner matrix stages,
   * not at the outer level.  This is to limit the concurrency to a per-agent fixed limit independent of the number
   * of JDK versions within the matrices.
   *
   * Each agent has a set of persistent (non-ephemeral) resources defined with the label, with a number equaling
   * the number max executors on the agent (by configuration convention).  Thus, there are two levels of concurrency
   * limits: max executors limits the number of jobs active in the agent, and stage concurrency limits the
   * total stages allowed to operate concurrently.  This is to maximize the total agent utilization while
   * not fanning-out too much due to the matrix stages.
   *
   * Every stage that interacts with the agent will acquire a lock with the following label:
   * <code>"${Constants.STAGE_CONCURRENCY_LIMITER_PREFIX}${env.NODE_NAME}"
   */
  static final String STAGE_CONCURRENCY_LIMITER_PREFIX = "stage-concurrency-limiter-"
}

// Set in setVariables and used in later functions
@Field private String deployJdk
@Field private String projectDir
@Field private String scmUrl
@Field private String scmBranch
@Field private List scmAdditionalAuditBranches
@Field private boolean scmShallow
@Field private int scmDepth
@Field private Integer lockPriority
@Field private String maven
@Field private String mavenOpts
@Field private String niceCmd
@Field private boolean ossindexEnabled
@Field private String mvnCommon

def defaultTestWhenExpression() {
  return fileExists(projectDir + '/src/test')
}

def defaultSonarqubeEnabledExpression() {
  // Do not run SonarQube for projects that are run in GitHub Actions.
  // They use sonarcloud.io instead.
  //
  return !fileExists(
    projectDir + '/.github/workflows/build.yml'
  )
}

@NonCPS
private static def findLastSonarqubeAnalysis(run) {
  def previous = run.previousBuild
  while (previous != null) {
    def actions = previous.getActions(ParametersAction)
    for (action in actions) {
      def gitCommit = action.getParameter(Constants.SONAR_GIT_COMMIT)?.value
      def time = action.getParameter(Constants.SONAR_ANALYSIS_TIME)?.value?.toLong()
      if (gitCommit != null && time != null) {
        return [
          gitCommit: gitCommit,
          time: time,
          analyzeNowReason: action.getParameter(Constants.SONAR_ANALYZE_NOW_REASON)?.value
        ]
      }
    }
    previous = previous.previousBuild
  }
  return null
}

private def defaultSonarqubeWhenExpressionImpl(Closure sonarqubeEnabledExpression) {
  // Must be enabled
  def sonarEnabled = sonarqubeEnabledExpression()
  def run = currentBuild.rawBuild
  run.addAction(new ParametersAction(
      new BooleanParameterValue(Constants.SONAR_ENABLED, sonarEnabled)
  ))
  run.save()
  run = null // Do not try to serialize
  echo "sonarqubeWhenExpression: saved: ${Constants.SONAR_ENABLED} = ${sonarEnabled}"
  if (!sonarEnabled) {
    echo "sonarqubeWhenExpression: SonarQube disabled on this project, skipping."
    return false
  }

  // Support manual configuration via parameters
  def sonarQubeAnalysisMode = params.sonarQubeAnalysis ?: 'Auto'
  if (sonarQubeAnalysisMode == 'Force') {
    echo "sonarqubeWhenExpression: analysis forced by parameter."
    return true
  }
  if (sonarQubeAnalysisMode == 'Skip') {
    echo "sonarqubeWhenExpression: analysis skipped by parameter."
    return false
  }

  // Find the most recent build that ran SonarQube analysis
  def lastAnalysis = findLastSonarqubeAnalysis(currentBuild.rawBuild)
  if (lastAnalysis == null) {
    echo "sonarqubeWhenExpression: last analysis not found, will run analysis."
    return true
  }
  def envAnalyzeNowReason = env[Constants.SONAR_ANALYZE_NOW_REASON]
  if (envAnalyzeNowReason != null && envAnalyzeNowReason != lastAnalysis.analyzeNowReason) {
    echo "sonarqubeWhenExpression: ${Constants.SONAR_ANALYZE_NOW_REASON}: \"${envAnalyzeNowReason}\".  Will run analysis."
    return true
  }
  if (lastAnalysis.time != null) {
    long currentTime = System.currentTimeMillis()
    // Handle system clock changes
    if (lastAnalysis.time > currentTime) {
      echo "sonarqubeWhenExpression: lastAnalysis.time is in the future, system time changed?  Will run analysis."
      return true
    }
    long daysSince = (currentTime - lastAnalysis.time) / Duration.ofDays(1).toMillis()
    if (daysSince >= Constants.SONAR_REANALYZE_DAYS) {
      echo "sonarqubeWhenExpression: lastAnalysis.time is more than ${Constants.SONAR_REANALYZE_DAYS} days ago, will run analysis."
      return true
    }
    if (
      daysSince >= Constants.SONAR_REANALYZE_DAYS_MONDAY
      && Instant.ofEpochMilli(currentTime).atZone(ZoneOffset.UTC).getDayOfWeek() == DayOfWeek.MONDAY
    ) {
      echo "sonarqubeWhenExpression: lastAnalysis.time is more than ${Constants.SONAR_REANALYZE_DAYS_MONDAY} days ago and today is Monday, will run analysis."
      return true
    }
  }
  // git diff to decide
  def numChanges = sh(
    script: """#!/bin/bash
set -e
set -o pipefail
set -f
# Make sure previous commit still exists
if ${niceCmd}git cat-file -e '${lastAnalysis.gitCommit}^{commit}'
then
  # Paths are relative to the Git repository root
  cd "\$(${niceCmd}git rev-parse --show-toplevel)"
  # Convert sparse checkout to Git pathspecs
  mapfile -t pathspecs < <(
    git sparse-checkout list |
    sed -e 's#^/##' \
        -e 's#^!#:(exclude)#' \
        -e 's#:(exclude)/#:(exclude)#' \
        -e 's#/\$#/**#'
  )
  ${niceCmd}git diff --name-only '${lastAnalysis.gitCommit}' HEAD -- "\${pathspecs[@]}" | wc -l
else
  echo -1
fi
""",
    returnStdout: true
  ).trim().toInteger()
  if (numChanges == -1) {
    echo "sonarqubeWhenExpression: previous commit ${lastAnalysis.gitCommit} not found, will run analysis."
    return true
  } else if (numChanges > 0) {
    echo "sonarqubeWhenExpression: ${numChanges} file${numChanges == 1 ? '' : 's'} changed since last analysis, will run analysis."
    return true
  } else {
    echo "sonarqubeWhenExpression: no files changed since last analysis, skipping."
    return false
  }
}
@Field private boolean sonarqubeWhenExpressionComputed
@Field private boolean sonarqubeWhenExpressionResult
def defaultSonarqubeWhenExpression(Closure sonarqubeEnabledExpression) {
  if (!sonarqubeWhenExpressionComputed) {
    sonarqubeWhenExpressionResult = defaultSonarqubeWhenExpressionImpl(sonarqubeEnabledExpression)
    sonarqubeWhenExpressionComputed = true
  }
  return sonarqubeWhenExpressionResult
}

def setVariables(scriptBinding, currentBuild, scm, params) {
  if (!scriptBinding.hasVariable('buildDiscarder')) {
    // See https://plugins.jenkins.io/build-history-manager/
    scriptBinding.setVariable('buildDiscarder', BuildHistoryManager([
      [
        // Keep most recent not_built build, which is useful to know which
        // builds have been superseded during their quiet period.
        conditions: [BuildResult(
          matchNotBuilt: true
        )],
        matchAtMost: 1,
        continueAfterMatch: false
      ],
      [
        // Keep most recent aborted build, which is useful to know what the build is waiting for
        // and to see that the build is still pending in Active and Blinkenlichten views.
        conditions: [BuildResult(
          matchAborted: true
        )],
        matchAtMost: 1,
        continueAfterMatch: false
      ],
      [
        // Keep most recent 50 success/unstable/failure builds
        conditions: [BuildResult(
          // All statuses except ABORTED from
          // https://github.com/jenkinsci/build-history-manager-plugin/blob/master/src/main/java/pl/damianszczepanik/jenkins/buildhistorymanager/model/conditions/BuildResultCondition.java
          matchSuccess: true,
          matchUnstable: true,
          matchFailure: true
        )],
        matchAtMost: 50,
        continueAfterMatch: false
      ],
      [
        actions: [DeleteBuild()]
      ]
    ]))
  }

  scriptBinding.setVariable('BuildPriority_description', Parameters.BuildPriority_description)
  scriptBinding.setVariable('abortOnUnreadyDependency_description', Parameters.abortOnUnreadyDependency_description)
  scriptBinding.setVariable('ossindexEnabled_description', Parameters.ossindexEnabled_description)
  scriptBinding.setVariable('requireLastBuild_description', Parameters.requireLastBuild_description)
  scriptBinding.setVariable('mavenDebug_description', Parameters.mavenDebug_description)

  scriptBinding.setVariable('PIPELINE_TIMEOUT', Timeouts.PIPELINE_TIMEOUT)
  scriptBinding.setVariable('TIMEOUT_UNIT', Timeouts.TIMEOUT_UNIT)

  if (!scriptBinding.hasVariable('deployJdk')) {
    // Matches build.yml:java-version
    scriptBinding.setVariable('deployJdk', '21')
  }
  deployJdk = scriptBinding.getVariable('deployJdk')

  if (!scriptBinding.hasVariable('buildJdks')) {
    scriptBinding.setVariable(
      'buildJdks',
      ['11', '17', '21', '25', '27'] // Changes must be copied to matrix axes.
    )
  }
  def buildJdks = scriptBinding.getVariable('buildJdks')
  if (!buildJdks.contains(deployJdk)) {
    throw new Exception("Invalid configuration: deployJdk ($deployJdk) must be in buildJdks ($buildJdks)")
  }

  if (!scriptBinding.hasVariable('testJdks')) {
    scriptBinding.setVariable(
      'testJdks',
      ['11', '17', '21', '25', '27'] // Changes must be copied to matrix axes.
    )
  }
  def testJdks = scriptBinding.getVariable('testJdks')
  if (!testJdks.contains(deployJdk)) {
    throw new Exception("Invalid configuration: deployJdk ($deployJdk) must be in testJdks ($testJdks)")
  }
  def missing = testJdks.findAll { !buildJdks.contains(it) }
  if (!missing.isEmpty()) {
    throw new Exception("Invalid configuration: testJdks contains values not in buildJdks: $missing")
  }

  if (!scriptBinding.hasVariable('upstreamProjects')) {
    scriptBinding.setVariable('upstreamProjects', [])
  }
  def upstreamProjects = scriptBinding.getVariable('upstreamProjects')

  if (!scriptBinding.hasVariable('cron')) {
    scriptBinding.setVariable('cron', upstreamProjects ?
      '0 0 31 2 *': // Never
      "TZ=UTC\nH 4 * * *"   // 10 PM CST / 11 PM CDT nightly
    )
  }

  if (!scriptBinding.hasVariable('projectDir')) {
    def scriptPath = currentBuild.rawBuild.parent.definition.scriptPath
    def defaultProjectDir
    if (scriptPath == 'Jenkinsfile') {
      defaultProjectDir = '.'
    } else if (scriptPath == 'book/Jenkinsfile') {
      defaultProjectDir = 'book'
    } else if (scriptPath == 'devel/Jenkinsfile') {
      defaultProjectDir = 'devel'
    } else {
      throw new Exception("Unexpected value for 'scriptPath': '$scriptPath'")
    }
    scriptBinding.setVariable('projectDir', defaultProjectDir)
  }
  projectDir = scriptBinding.getVariable('projectDir')

  if (!scriptBinding.hasVariable('disableSubmodules')) {
    scriptBinding.setVariable('disableSubmodules', true)
  }

  if (!scriptBinding.hasVariable('sparseCheckoutPaths')) {
    def defaultSparseCheckoutPaths
    if (projectDir == '.') {
      defaultSparseCheckoutPaths = [
        [path:'/*'],
        [path:'!/book/'],
        [path:'/book/pom.xml'],
        [path:'!/devel/']
      ]
    } else if (projectDir == 'book' || projectDir == 'devel') {
      defaultSparseCheckoutPaths = [
        [path:'/.gitignore'],
        [path:'/.gitmodules'],
        [path:"/$projectDir/"]
      ]
    } else {
      throw new Exception("Unexpected value for 'projectDir': '$projectDir'")
    }
    scriptBinding.setVariable('sparseCheckoutPaths', defaultSparseCheckoutPaths)
  }

  if (!scriptBinding.hasVariable('scmUrl')) {
    // Automatically determine Git URL: https://stackoverflow.com/a/38255364
    if (scm.userRemoteConfigs.size() == 1) {
      scriptBinding.setVariable('scmUrl', scm.userRemoteConfigs[0].url)
    } else {
      throw new Exception("Precisely one SCM remote expected: '" + scm.userRemoteConfigs + "'")
    }
  }
  scmUrl = scriptBinding.getVariable('scmUrl')

  if (!scriptBinding.hasVariable('scmBranch')) {
    // Automatically determine branch
    if (scm.branches.size() == 1) {
      def scmBranchPrefix = 'refs/heads/'
      def defaultScmBranch = scm.branches[0].name
      if (defaultScmBranch.startsWith(scmBranchPrefix)) {
        defaultScmBranch = defaultScmBranch.substring(scmBranchPrefix.length())
        scriptBinding.setVariable('scmBranch', defaultScmBranch)
      } else {
        throw new Exception("SCM branch does not start with '$scmBranchPrefix': '$defaultScmBranch'")
      }
    } else {
      throw new Exception("Precisely one SCM branch expected: '" + scm.branches + "'")
    }
  }
  scmBranch = scriptBinding.getVariable('scmBranch')

  if (scriptBinding.hasVariable('scmAdditionalAuditBranches')) {
    def scmAabVar = scriptBinding.getVariable('scmAdditionalAuditBranches')
    // Normalize to List<String>
    if (scmAabVar instanceof List) {
      // Convert each value to String
      scmAdditionalAuditBranches = scmAabVar.collect { it.toString() }
    } else {
      // Convert into List<String>
      scmAdditionalAuditBranches = [scmAabVar.toString()]
    }
  } else {
    // No default, only performed on projects that opt-in
    scmAdditionalAuditBranches = []
    scriptBinding.setVariable('scmAdditionalAuditBranches', scmAdditionalAuditBranches)
  }

  if (!scriptBinding.hasVariable('scmBrowser')) {
    // Automatically determine SCM browser
    def aoappsPrefix        = '/srv/git/ao-apps/'
    def newmediaworksPrefix = '/srv/git/nmwoss/'
    def defaultScmBrowser
    if (scmUrl.startsWith(aoappsPrefix)) {
      // Is also mirrored to GitHub user "ao-apps"
      def repo = scmUrl.substring(aoappsPrefix.length())
      if (repo.endsWith('.git')) {
        repo = repo.substring(0, repo.length() - 4)
      }
      defaultScmBrowser = [$class: 'GithubWeb',
        repoUrl: 'https://github.com/ao-apps/' + repo
      ]
    } else if (scmUrl.startsWith(newmediaworksPrefix)) {
      // Is also mirrored to GitHub user "newmediaworks"
      def repo = scmUrl.substring(newmediaworksPrefix.length())
      if (repo.endsWith('.git')) {
        repo = repo.substring(0, repo.length() - 4)
      }
      defaultScmBrowser = [$class: 'GithubWeb',
        repoUrl: 'https://github.com/newmediaworks/' + repo
      ]
    } else if (scmUrl.startsWith('/srv/git/') || scmUrl.startsWith('ssh://')) {
      // No default
      defaultScmBrowser = null
    } else {
      throw new Exception("Unexpected SCM URL: '$scmUrl'")
    }
    scriptBinding.setVariable('scmBrowser', defaultScmBrowser)
  }

  if (!scriptBinding.hasVariable('scmShallow')) {
    scmShallow = false
    scriptBinding.setVariable('scmShallow', scmShallow)
  } else {
    scmShallow = scriptBinding.getVariable('scmShallow').toString().toBoolean()
  }

  if (!scriptBinding.hasVariable('scmDepth')) {
    scmDepth = 20
    scriptBinding.setVariable('scmDepth', scmDepth)
  } else {
    scmDepth = scriptBinding.getVariable('scmDepth').toString().toInteger()
  }

  // Variables temporarily used in project resolution
  def tempUpstreamProjectsCache = [:]
  def tempJenkins = Jenkins.get()
  // Find the current project
  def tempCurrentWorkflowJob = currentBuild.rawBuild.parent
  if (!(tempCurrentWorkflowJob instanceof org.jenkinsci.plugins.workflow.job.WorkflowJob)) {
    throw new Exception("tempCurrentWorkflowJob is not a WorkflowJob: $tempCurrentWorkflowJob")
  }

  // Prune set of upstreamProjects
  def prunedUpstreamProjects = pruneUpstreamProjects(tempJenkins, tempUpstreamProjectsCache, tempCurrentWorkflowJob, upstreamProjects)
  scriptBinding.setVariable('prunedUpstreamProjects', prunedUpstreamProjects)

  if (!scriptBinding.hasVariable('buildPriority')) {
    // Find the longest path through all upstream projects, which will be used as both job priority and
    // nice value.  This will ensure proper build order in all cases.  However, it may prevent some
    // possible concurrency since reduction to simple job priority number loses information about which
    // are critical paths on the upstream project graph.
    def defaultBuildPriority = getDepth(tempJenkins, tempUpstreamProjectsCache, [:], tempCurrentWorkflowJob, prunedUpstreamProjects)
    if (defaultBuildPriority > 30) throw new Exception("defaultBuildPriority > 30, increase global configuration: $defaultBuildPriority")
    scriptBinding.setVariable('buildPriority', defaultBuildPriority)
  }
  def buildPriority = scriptBinding.getVariable('buildPriority')
  if (buildPriority < 1 || buildPriority > 30) {
    throw new Exception("buildPriority out of range 1 - 30: $buildPriority")
  }

  // BuildPriority can be overridden by admin via parameter, use default when is first build without parameter
  def buildPriorityFromParam = (params.BuildPriority == null) ? buildPriority : (params.BuildPriority as Integer)

  // Lock priority is opposite, where higher values are done first
  if (!scriptBinding.hasVariable('lockPriority')) {
    scriptBinding.setVariable('lockPriority', -buildPriorityFromParam)
  }
  this.lockPriority = scriptBinding.getVariable('lockPriority')

  if (!scriptBinding.hasVariable('quietPeriod')) {
    scriptBinding.setVariable('quietPeriod', 5)
  }

  if (!scriptBinding.hasVariable('nice')) {
    def defaultNice = buildPriorityFromParam - 1
    if (defaultNice < 0) defaultNice = 0
    else if (defaultNice > 19) defaultNice = 19
    scriptBinding.setVariable('nice', defaultNice)
  }
  def nice = scriptBinding.getVariable('nice')

  if (!scriptBinding.hasVariable('maven')) {
    scriptBinding.setVariable('maven', 'maven-3')
  }
  maven = scriptBinding.getVariable('maven')

  if (!scriptBinding.hasVariable('mavenOpts')) {
    scriptBinding.setVariable('mavenOpts', '-Djansi.force')
  }
  mavenOpts = scriptBinding.getVariable('mavenOpts')

  if (!scriptBinding.hasVariable('extraProfiles')) {
    scriptBinding.setVariable('extraProfiles', [])
  }
  def extraProfiles = scriptBinding.getVariable('extraProfiles')

  // Determine nice command prefix or empty string for none
  niceCmd = (nice == 0) ? '' : "nice -n$nice "
  scriptBinding.setVariable('niceCmd', niceCmd)

  if (!scriptBinding.hasVariable('sonarQubeAnalysis_choices')) {
    def lastAnalysisEnabled = null
    def previous = currentBuild.rawBuild.previousBuild
    while (previous != null) {
      // Check all ParametersAction in this build
      if (previous.getActions(ParametersAction).find {
        (lastAnalysisEnabled = it?.getParameter(Constants.SONAR_ENABLED)?.value) != null
      }) {
        break
      }
      previous = previous.previousBuild
    }
    if (lastAnalysisEnabled == null || lastAnalysisEnabled) {
      scriptBinding.setVariable('sonarQubeAnalysis_choices', Parameters.sonarQubeAnalysis_choices)
    } else {
      scriptBinding.setVariable('sonarQubeAnalysis_choices', Parameters.sonarQubeAnalysis_choices_disabled)
    }
  }

  if (!scriptBinding.hasVariable('sonarQubeAnalysis_description')) {
    scriptBinding.setVariable('sonarQubeAnalysis_description', Parameters.sonarQubeAnalysis_description)
  }

  if (!scriptBinding.hasVariable('failureEmailTo')) {
    scriptBinding.setVariable('failureEmailTo', 'support@aoindustries.com')
  }

  // Common settings
  ossindexEnabled = (params.ossindexEnabled == null || params.ossindexEnabled.toString().toBoolean())
  def ossindexSkip = !ossindexEnabled
  //echo "params.ossindexEnabled: ${params.ossindexEnabled}, ossindexEnabled: ${ossindexEnabled}, ossindexSkip: ${ossindexSkip}"
  def mvnCommonArgs = [
    '-Dstyle.color=always',
    '-Dmaven.gitcommitid.nativegit=true',
    "-Dossindex.skip=${ossindexSkip}",
    "-DrequireLastBuild=${params.requireLastBuild ?: false}",
    "-Djenkins.buildNumber=${currentBuild.number}",
    '-N',
    "-Pjenkins,POST-SNAPSHOT${extraProfiles.isEmpty() ? '' : (',' + extraProfiles.join(','))}"
  ]
  if (params.mavenDebug) {
    mvnCommonArgs.add(0, '-X')
  }
  scriptBinding.setVariable('mvnCommon', mvnCommonArgs.join(' '))
  mvnCommon = scriptBinding.getVariable('mvnCommon')

  // Phases for Build stage
  scriptBinding.setVariable('buildPhases', 'clean process-test-classes')
}

/*
 * Finds the upstream projects for the given job.
 * Returns an array of upstream projects, possibly empty but never null
 */
@NonCPS
private static def getUpstreamProjects(jenkins, upstreamProjectsCache, workflowJob) {
  def fullName = workflowJob.fullName
  def upstreamProjects = upstreamProjectsCache[fullName]
  if (upstreamProjects == null) {
    upstreamProjects = []
    workflowJob.triggers?.each {triggerDescriptor, trigger ->
      if (trigger instanceof jenkins.triggers.ReverseBuildTrigger) {
        trigger.upstreamProjects.split(',').each {upstreamProject ->
          upstreamProject = upstreamProject.trim()
          if (upstreamProject != '') {
            upstreamProjects << upstreamProject
          }
        }
      }
    }
    upstreamProjectsCache[fullName] = upstreamProjects
  }
  return upstreamProjects
}

/*
 * Gets the set of full names for the given workflowJob and all transitive upstream projects.
 */
@NonCPS
private static def getAllUpstreamProjects(jenkins, upstreamProjectsCache, allUpstreamProjectsCache, workflowJob) {
  def fullName = workflowJob.fullName
  def allUpstreamProjects = allUpstreamProjectsCache[fullName]
  if (allUpstreamProjects == null) {
    if (allUpstreamProjectsCache.containsKey(fullName)) {
      throw new Exception("$fullName: Loop detected in upstream project graph")
    }
    // Add to map with null for loop detection
    allUpstreamProjectsCache[fullName] = null
    // Create new set
    allUpstreamProjects = [] as Set<String>
    // Always contains self
    allUpstreamProjects << fullName
    // Transitively add all
    for (upstreamProject in getUpstreamProjects(jenkins, upstreamProjectsCache, workflowJob)) {
      def upstreamWorkflowJob = jenkins.getItem(upstreamProject, workflowJob)
      if (upstreamWorkflowJob == null) {
        throw new Exception("$fullName: upstreamWorkflowJob not found: '$upstreamProject'")
      }
      if (!(upstreamWorkflowJob instanceof org.jenkinsci.plugins.workflow.job.WorkflowJob)) {
        throw new Exception("$fullName: $upstreamProject: upstreamWorkflowJob is not a WorkflowJob: $upstreamWorkflowJob")
      }
      allUpstreamProjects.addAll(getAllUpstreamProjects(jenkins, upstreamProjectsCache, allUpstreamProjectsCache, upstreamWorkflowJob))
    }
    // Cache result
    allUpstreamProjectsCache[fullName] = allUpstreamProjects
  }
  return allUpstreamProjects
}

/*
 * Prunes upstream projects in two ways:
 *
 * 1) Remove duplicates by job fullName (handles different relative paths to same project)
 *
 * 2) Removes direct upstream projects that are also transitive through others
 */
@NonCPS
private static def pruneUpstreamProjects(jenkins, upstreamProjectsCache, currentWorkflowJob, upstreamProjects) {
  // Quick unique by name, and ensures a new object to not affect parameter
  upstreamProjects = upstreamProjects.unique()
  // Find the set of all projects for each upstreamProject
  def upstreamFullNames = []
  def allUpstreamProjects = []
  def allUpstreamProjectsCache = [:]
  for (upstreamProject in upstreamProjects) {
    def upstreamWorkflowJob = jenkins.getItem(upstreamProject, currentWorkflowJob)
    if (upstreamWorkflowJob == null) {
      throw new Exception("${currentWorkflowJob.fullName}: upstreamWorkflowJob not found: '$upstreamProject'")
    }
    if (!(upstreamWorkflowJob instanceof org.jenkinsci.plugins.workflow.job.WorkflowJob)) {
      throw new Exception("${currentWorkflowJob.fullName}: $upstreamProject: upstreamWorkflowJob is not a WorkflowJob: $upstreamWorkflowJob")
    }
    upstreamFullNames << upstreamWorkflowJob.fullName
    allUpstreamProjects << getAllUpstreamProjects(jenkins, upstreamProjectsCache, allUpstreamProjectsCache, upstreamWorkflowJob)
  }
  allUpstreamProjectsCache = null
  // Prune upstream, quadratic algorithm
  def pruned = []
  def len = upstreamProjects.size()
  assert len == upstreamFullNames.size()
  assert len == allUpstreamProjects.size()
  for (int i = 0; i < len; i++) {
    def upstreamFullName = upstreamFullNames[i]
    // Make sure no contained by any other upstream
    def transitiveOnOther = false
    for (int j = 0; j < len; j++) {
      if (j != i && allUpstreamProjects[j].contains(upstreamFullName)) {
        //echo "pruneUpstreamProjects: ${currentWorkflowJob.fullName}: Pruned due to transitive: $upstreamFullName found in ${upstreamProjects[j]}"
        transitiveOnOther = true
        break
      }
    }
    if (!transitiveOnOther) {
      //echo "pruneUpstreamProjects: ${currentWorkflowJob.fullName}: Direct: ${upstreamProjects[i]}"
      pruned << upstreamProjects[i]
    }
  }
  return pruned
}

/*
 * Finds the depth of the given job in the upstream project graph
 * Top-most projects will be 1, which matches the job priorities for Priority Sorter plugin
 *
 * Uses depthMap for tracking
 *
 * Mapping from project full name to depth, where final depth is >= 1
 * During traversal, a project is first added to the map with a value of 0, which is used to detect graph loops
 */
@NonCPS
private static def getDepth(jenkins, upstreamProjectsCache, depthMap, workflowJob, jobUpstreamProjects) {
  def fullName = workflowJob.fullName
  def depth = depthMap[fullName]
  if (depth == null) {
    // Add to map with value 0 for loop detection
    depthMap[fullName] = 0
    def maxUpstream = 0
    jobUpstreamProjects.each {upstreamProject ->
      def upstreamWorkflowJob = jenkins.getItem(upstreamProject, workflowJob)
      if (upstreamWorkflowJob == null) {
        throw new Exception("$fullName: upstreamWorkflowJob not found: '$upstreamProject'")
      }
      if (!(upstreamWorkflowJob instanceof org.jenkinsci.plugins.workflow.job.WorkflowJob)) {
        throw new Exception("$fullName: $upstreamProject: upstreamWorkflowJob is not a WorkflowJob: $upstreamWorkflowJob")
      }
      def upstreamProjects = getUpstreamProjects(jenkins, upstreamProjectsCache, upstreamWorkflowJob)
      def upstreamDepth = getDepth(jenkins, upstreamProjectsCache, depthMap, upstreamWorkflowJob, upstreamProjects)
      if (upstreamDepth > maxUpstream) maxUpstream = upstreamDepth
    }
    depth = maxUpstream + 1
    //echo "$fullName: $depth"
    depthMap[fullName] = depth
  } else if (depth == 0) {
    throw new Exception("$fullName: Loop detected in upstream project graph")
  }
  return depth
}

/*
 * Determines whether to continue the current build.  The build will continue when the
 * currentBuild.result is null, SUCCESS, or UNSTABLE.
 */
def continueCurrentBuild() {
  return currentBuild.result == null ||
         currentBuild.result == hudson.model.Result.SUCCESS ||
         currentBuild.result == hudson.model.Result.UNSTABLE
}

//
// Scripts pulled out of pipeline due to "General error during class generation: Method too large"
//

// Make sure working tree not modified after checkout
@NonCPS
private static def checkTreeUnmodifiedScriptCheckout(niceCmd) {
  return """#!/bin/bash
s="\$(${niceCmd}git status --short)"
if [ "\$s" != "" ]
then
  echo "Working tree modified after checkout:"
  echo "\$s"
  exit 1
fi
"""
}

// Make sure working tree not modified by build or test
@NonCPS
private static def checkTreeUnmodifiedScriptBuild(niceCmd) {
  return """#!/bin/bash
s="\$(${niceCmd}git status --short)"
if [ "\$s" != "" ]
then
  echo "Working tree modified during build or test:"
  echo "\$s"
  exit 1
fi
"""
}

// Temporarily move surefire-reports before withMaven to avoid duplicate logging of test results
@NonCPS
private static def moveSurefireReportsScript() {
  return """#!/bin/bash
if [ -d target/surefire-reports ]
then
  mv target/surefire-reports target/surefire-reports.do-not-report-twice
fi
"""
}

// Restore surefire-reports
@NonCPS
private static def restoreSurefireReportsScript() {
  return """#!/bin/bash
if [ -d target/surefire-reports.do-not-report-twice ]
then
  mv target/surefire-reports.do-not-report-twice target/surefire-reports
fi
"""
}

// Make sure working tree not modified by deploy
@NonCPS
private static def checkTreeUnmodifiedScriptDeploy(niceCmd) {
  return """#!/bin/bash
s="\$(${niceCmd}git status --short)"
if [ "\$s" != "" ]
then
  echo "Working tree modified during deploy:"
  echo "\$s"
  exit 1
fi
"""
}

private def withTimeoutHandling(stepTimeout, Closure body) {
  try {
    timeout(time: stepTimeout, unit: Timeouts.TIMEOUT_UNIT) {
      body.call()
    }
  } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException e) {
    if (e.isActualInterruption()) {
      echo 'Rethrowing actual interruption instead of converting timeout to failure'
      throw e
    }
    if (currentBuild.result == null || currentBuild.result == hudson.model.Result.ABORTED) {
      error((e.message == null) ? 'Converting timeout to failure' : "Converting timeout to failure: ${e.message}")
    }
  }
}

def checkReadySteps() {
  // Not locking on STAGE_CONCURRENCY_LIMITER since this function is entirely controller-side (no calls to agent)
  withTimeoutHandling(Timeouts.CHECK_READY_STEPS_TIMEOUT, {
    try {
      // See https://javadoc.jenkins.io/jenkins/model/Jenkins.html
      // See https://javadoc.jenkins.io/hudson/model/Job.html
      // See https://javadoc.jenkins.io/hudson/model/Run.html
      // See https://javadoc.jenkins.io/hudson/model/Result.html
      def jenkins = Jenkins.get()
      // Get the mapping of all active dependencies and their current status
      def upstreamProjectsCache = [:]
      def allUpstreamProjectsCache = [:]
      // Find the current project
      def currentWorkflowJob = currentBuild.rawBuild.parent
      if (!(currentWorkflowJob instanceof org.jenkinsci.plugins.workflow.job.WorkflowJob)) {
        throw new Exception("currentWorkflowJob is not a WorkflowJob: ${currentWorkflowJob.fullName}")
      }
      // Get all upstream projects (and the current)
      def allUpstreamProjects = getAllUpstreamProjects(
        jenkins,
        upstreamProjectsCache,
        allUpstreamProjectsCache,
        currentWorkflowJob
      )
      // Remove current project
      if (!allUpstreamProjects.removeElement(currentWorkflowJob.fullName)) {
        throw new Exception("currentWorkflowJob is not in allUpstreamProjects: ${currentWorkflowJob.fullName}")
      }
      // Check queue and get statuses, stop searching on first found unready
      allUpstreamProjects.each {upstreamProject ->
        def upstreamWorkflowJob = jenkins.getItemByFullName(upstreamProject)
        if (upstreamWorkflowJob == null) {
          throw new Exception("${currentWorkflowJob.fullName}: upstreamWorkflowJob not found: '$upstreamProject'")
        }
        if (!(upstreamWorkflowJob instanceof org.jenkinsci.plugins.workflow.job.WorkflowJob)) {
          throw new Exception("${currentWorkflowJob.fullName}: $upstreamProject: upstreamWorkflowJob is not a WorkflowJob: $upstreamWorkflowJob")
        }
        def lastBuild = upstreamWorkflowJob.getLastBuild()
        if (lastBuild == null) {
          throw new IllegalStateException("${currentWorkflowJob.fullName}: Aborting due to dependency never built: ${upstreamWorkflowJob.fullName}")
        }
        if (lastBuild.isBuilding()) {
          throw new IllegalStateException("${currentWorkflowJob.fullName}: Aborting due to dependency currently building: ${upstreamWorkflowJob.fullName} #${lastBuild.number}")
        }
        def result = lastBuild.result
        if (result != hudson.model.Result.SUCCESS) {
          throw new IllegalStateException("${currentWorkflowJob.fullName}: Aborting due to dependency last build not successful: ${upstreamWorkflowJob.fullName} #${lastBuild.number} is $result")
        }
      }
    } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException e) {
      // rethrow timeout
      throw e
    } catch (IllegalStateException e) {
      // It is assumed the only cause of IllegalStateException is our own throws
      catchError(message: 'Aborted due to dependencies not ready', buildResult: 'ABORTED', stageResult: 'ABORTED') {
        error(e.message)
      }
    }
  })
}

/*
 * Actual git checkout used by both attempts.
 */
private def gitCheckout(scmUrl, scmBranch, scmBrowser, sparseCheckoutPaths, disableSubmodules) {
  checkout scm: [$class: 'GitSCM',
    userRemoteConfigs: [[
      url: scmUrl,
      refspec: "+refs/heads/$scmBranch:refs/remotes/origin/$scmBranch"
    ]],
    branches: [[name: "refs/heads/$scmBranch"]],
    browser: scmBrowser,
    extensions: [
      // CleanCheckout was too aggressive and removed the workspace .m2 folder, added "sh" steps below
      // [$class: 'CleanCheckout'],
      [$class: 'CloneOption',
        // See JENKINS-45586 at https://github.com/jenkinsci/git-plugin/issues/3148
        shallow: scmShallow,
        depth: scmShallow ? scmDepth : 0,
        honorRefspec: true,
        noTags: scmShallow
      ],
      [$class: 'SparseCheckoutPaths',
        sparseCheckoutPaths: sparseCheckoutPaths
      ],
      [$class: 'SubmoduleOption',
        disableSubmodules: disableSubmodules,
        shallow: scmShallow,
        depth: scmShallow ? scmDepth : 0
      ]
    ]
  ]
}

/*
 * Git version 2.34.1 is failing when fetching without submodules, which is our most common usage.
 * It fails only on the first fetch, then succeeds on subsequent fetches.
 * This issue is expected to be resolved in 2.35.1.
 *
 * To workaround this issue, we are allowing to retry the Git fetch by catching the first failure.
 *
 * See https://github.com/git/git/commit/c977ff440735e2ddc2ef18b18ae9a653bb8650fe
 * See https://gitlab.com/gitlab-org/gitlab/-/issues/27287
 *
 * TODO: Remove once on Git >= 2.35.1
 */
def workaroundGit27287Steps(scmUrl, scmBranch, scmBrowser, sparseCheckoutPaths, disableSubmodules) {
  lock(
    label: "${Constants.STAGE_CONCURRENCY_LIMITER_PREFIX}${env.NODE_NAME}",
    quantity: 1,
    priority: this.lockPriority,
    reason: "Workaround Git #27287"
  ) {
    withTimeoutHandling(Timeouts.WORKAROUND_GIT_27287_STEPS_TIMEOUT, {
      // See https://www.jenkins.io/doc/pipeline/steps/params/gitscm/
      // See https://www.jenkins.io/doc/pipeline/steps/workflow-scm-step/#checkout-check-out-from-version-control
      // See https://stackoverflow.com/questions/43293334/sparsecheckout-in-jenkinsfile-pipeline
      catchError(message: 'Git 2.34.1 first fetch fails when not fetching submodules, will retry', buildResult: 'SUCCESS', stageResult: 'UNSTABLE') {
        gitCheckout(scmUrl, scmBranch, scmBrowser, sparseCheckoutPaths, disableSubmodules)
      }
    })
  }
}

def checkoutScmSteps(projectDir, niceCmd, scmUrl, scmBranch, scmBrowser, sparseCheckoutPaths, disableSubmodules) {
  lock(
    label: "${Constants.STAGE_CONCURRENCY_LIMITER_PREFIX}${env.NODE_NAME}",
    quantity: 1,
    priority: this.lockPriority,
    reason: "Checkout SCM"
  ) {
    withTimeoutHandling(Timeouts.CHECKOUT_SCM_STEPS_TIMEOUT, {
      gitCheckout(scmUrl, scmBranch, scmBrowser, sparseCheckoutPaths, disableSubmodules)
      sh "${niceCmd}git verify-commit HEAD"
      sh "${niceCmd}git reset --hard"
      // git clean -fdx was iterating all of /.m2 despite being ignored
      sh "${niceCmd}git clean -fx -e ${(projectDir == '.') ? '/.m2' : ('/' + projectDir + '/.m2')}"
      // Remove things not removed by "git clean" since are in .gitignore
      sh "${niceCmd}rm audit-output.log audit-release-branch audit-release-branch@* $projectDir/target $projectDir/target-jdk-* -rf"
      // Make sure working tree not modified after checkout
      sh checkTreeUnmodifiedScriptCheckout(niceCmd)
    })
  }
}

def codePolicyCheckSteps(niceCmd) {
  lock(
    label: "${Constants.STAGE_CONCURRENCY_LIMITER_PREFIX}${env.NODE_NAME}",
    quantity: 1,
    priority: this.lockPriority,
    reason: "Code Policy Checks"
  ) {
    withTimeoutHandling(Timeouts.CODE_POLICY_CHECK_STEPS_TIMEOUT, {
      // See also: docs-ao:developer/bin/add-classname-to-unqualified-javadocs
      // See also: docs-ao:developer/git-hooks/pre-commit.check-javadocs
      sh """#!/bin/bash
set -o errexit
set -o nounset
set -o pipefail

shopt -s nullglob

# Redirect output to stderr.
exec 1>&2

cd "\$(${niceCmd}git rev-parse --show-toplevel)"

errs="\$(${niceCmd}git grep -n -E '^\\s*/?\\*+.*\\{?@(link|linkplain|see)\\s+#' -- '*.java' || [[ \$? -le 1 ]])"

if [ "\$errs" != '' ]
then
  echo -e '\\e[0;33m' # Yellow, matching the color of Git warnings
  echo 'Unqualified javadoc references detected.  These can break reproducible builds:'
  echo ''
  echo "\$errs"
  echo ''
  echo 'Please resolve with "add-classname-to-unqualified-javadocs"'
  echo -e '\\e[0m'
  exit 1
fi
exit 0
"""
    })
  }
}

private def executeMavenWithAuditLogVerification(boolean scanAuditLog, String mvnCommand) {
  if (scanAuditLog) {
    // tee the log to catch ossindex auth failures
    sh "set -o pipefail; ${mvnCommand} 2>&1 | tee audit-output.log"
    // Read the step output back to check for hidden soft warnings
    def logContent = readFile('audit-output.log')
    def auditError;
    if (logContent.contains('HTTP/1.1 401 Unauthorized')) {
      auditError = 'HTTP/1.1 401 Unauthorized';
    } else if (logContent.contains('HTTP/1.1 402 Payment Required')) {
      auditError = 'HTTP/1.1 402 Payment Required';
    } else if (logContent.contains('Failed to fetch component-reports')) {
      auditError = 'Failed to fetch component-reports';
    }
    if (auditError != null) {
      unstable("Sonatype OSS Index security audit failed: ${auditError}")
    }
  } else {
    sh "${mvnCommand}"
  }
}

// Tracks which repositories directories have been used during the build.
// Any .m2/repository-jdk-* directory that was not used is deleted after successful deploy.
@Field private Set<String> jdkRepositoriesUsed = ConcurrentHashMap.newKeySet()

def buildSteps(projectDir, niceCmd, maven, deployJdk, mavenOpts, mvnCommon, jdk, buildPhases, testWhenExpression, testJdks) {
  lock(
    label: "${Constants.STAGE_CONCURRENCY_LIMITER_PREFIX}${env.NODE_NAME}",
    quantity: 1,
    priority: this.lockPriority,
    reason: "Build (JDK ${jdk})"
  ) {
    withTimeoutHandling(Timeouts.BUILD_STEPS_TIMEOUT, {
      dir(projectDir) {
        def jdkRepository = "repository-jdk-$jdk".toString()
        jdkRepositoriesUsed.add(jdkRepository)
        dir(".m2/$jdkRepository") {
          sh """#!/bin/bash
set -o errexit
set -o nounset

# The number of days at which cleanup will never occur
cleanup_minimum=60
# The number of days at which cleanup is guaranteed
cleanup_force=180
# The cleanup probability percentage per day
probability=3

now=\$(date +%s)

for marker in ao-cleanup-time ao-cleanup-check
do
  if [ ! -e "\$marker" ] || [ "\$(stat -c %Y "\$marker")" -gt "\$now" ]
  then
    touch "\$marker"
  fi
done

cleanup_time=\$(stat -c %Y ao-cleanup-time)
cleanup_check=\$(stat -c %Y ao-cleanup-check)

# Only roll clean-up once per day maximum
if (( now - cleanup_check < 86400 ))
then
  exit 0
fi

touch ao-cleanup-check

age_days=\$(( (now - cleanup_time) / 86400 ))

if (( age_days <= cleanup_minimum ))
then
  probability=0
elif (( age_days >= cleanup_force ))
then
  probability=100
fi

roll=\$(( RANDOM % 100 ))
echo "Repo age: \${age_days}d | Cleanup chance: \${probability}% | Rolled: \${roll}"

if (( roll < probability ))
then
  echo "Cleaning repository directory..."
  ${niceCmd}find . -mindepth 1 -maxdepth 1 -type d -exec rm -rf -- {} +
  touch ao-cleanup-time
fi
"""
        }
        withMaven(
          maven: maven,
          mavenOpts: mavenOpts,
          mavenLocalRepo: ".m2/$jdkRepository",
          jdk: "jdk-$jdk"
        ) {
          executeMavenWithAuditLogVerification(
            jdk == deployJdk && ossindexEnabled,
            "${niceCmd}$MVN_CMD $mvnCommon -U ${jdk == deployJdk ? '' : "-Dalt.build.dir=target-jdk-$jdk -Pjenkins-build-altjdk "}$buildPhases"
          )
        }
        script {
          // Create a separate copy for "Deploy Tests" stage
          if (jdk == deployJdk && testWhenExpression.call()) {
            testJdks.each() {testJdk ->
              if (testJdk != deployJdk) {
                sh "${niceCmd}rm target-jdk-$deployJdk-$testJdk -rf"
                sh "${niceCmd}cp -al target target-jdk-$deployJdk-$testJdk"
              }
            }
          }
        }
      }
    })
  }
}

def testSteps(projectDir, niceCmd, deployJdk, maven, mavenOpts, mvnCommon, jdk, testJdk) {
  lock(
    label: "${Constants.STAGE_CONCURRENCY_LIMITER_PREFIX}${env.NODE_NAME}",
    quantity: 1,
    priority: this.lockPriority,
    reason: "${jdk == testJdk ? 'Self Test' : 'Deploy Test'} (JDK ${testJdk})"
  ) {
    withTimeoutHandling(Timeouts.TEST_STEPS_TIMEOUT, {
      def buildDir  = "target${(testJdk == jdk) ? (jdk == deployJdk ? '' : "-jdk-$jdk") : ("-jdk-$jdk-$testJdk")}"
      def coverage  = "${(jdk == deployJdk && testJdk == deployJdk && fileExists(projectDir + '/src/main/java') && fileExists(projectDir + '/src/test')) ? '-Pcoverage' : '-P!coverage'}"
      def testGoals = "${(coverage == '-Pcoverage') ? 'jacoco:prepare-agent surefire:test jacoco:report' : 'surefire:test'}"
      dir(projectDir) {
        def jdkRepository = "repository-jdk-$testJdk".toString()
        jdkRepositoriesUsed.add(jdkRepository)
        withMaven(
          maven: maven,
          mavenOpts: mavenOpts,
          mavenLocalRepo: ".m2/$jdkRepository",
          jdk: "jdk-$testJdk"
        ) {
          // Note, no "-U" here since the build phases have already downloaded all the latest snapshots,
          // and we do not get any snapshots from external sources so the straggling downloads during tests will be limited.
          sh "${niceCmd}$MVN_CMD $mvnCommon -Dalt.build.dir=$buildDir $coverage $testGoals"
        }
      }
    })
  }
}

/**
 * Clean any per-JDK repositories not used by this build.
 */
private def cleanupUnusedJdkRepositories() {
  //echo "JDK repositories used: ${jdkRepositoriesUsed}"
  def repositoriesOutput = sh(
    script: '''
      cd .m2 &&
      for repository in repository-jdk-*; do
        [ -d "$repository" ] && printf '%s\\n' "$repository"
      done
    ''',
    returnStdout: true
  ).trim()
  def repositories = repositoriesOutput ? repositoriesOutput.split('\n') : []
  //echo "Found ${repositories.size()} matching Maven repository directories"
  //jdkRepositoriesUsed.each { repository ->
  //  echo "Used: '${repository}' (${repository.getClass().name})"
  //}
  //repositories.each { repository ->
  //  echo "Discovered: '${repository}' (${repository.getClass().name}), contains=${jdkRepositoriesUsed.contains(repository)}"
  //}
  def unusedRepositories = repositories.findAll { repository ->
    !jdkRepositoriesUsed.contains(repository)
  }
  //echo "Unused Maven repositories: ${unusedRepositories}"
  unusedRepositories.each { repository ->
    echo "Removing unused Maven repository: ${repository}"
    dir(".m2/$repository") {
      deleteDir()
    }
  }
}

def deploySteps(projectDir, niceCmd, deployJdk, maven, mavenOpts, mvnCommon) {
  lock(
    label: "${Constants.STAGE_CONCURRENCY_LIMITER_PREFIX}${env.NODE_NAME}",
    quantity: 1,
    priority: this.lockPriority,
    reason: "Deploy (JDK ${deployJdk})"
  ) {
    withTimeoutHandling(Timeouts.DEPLOY_STEPS_TIMEOUT, {
      // Make sure working tree not modified by build or test
      sh checkTreeUnmodifiedScriptBuild(niceCmd)
      dir(projectDir) {
        // Download artifacts from last successful build of this job
        // See https://plugins.jenkins.io/copyartifact/
        // See https://www.jenkins.io/doc/pipeline/steps/copyartifact/#copyartifacts-copy-artifacts-from-another-project
        copyArtifacts(
          projectName: "/${JOB_NAME}",
          selector: lastSuccessful(stable: true),
          // *.pom included so pom-only projects have something to successfully download
          // The other extensions match the types processed by ao-ant-tasks
          filter: '**/*.pom, **/*.aar, **/*.jar, **/*.war, **/*.zip',
          target: 'target/last-successful-artifacts',
          flatten: true,
          optional: (params.requireLastBuild == null) ? true : !params.requireLastBuild
        )
        // Temporarily move surefire-reports before withMaven to avoid duplicate logging of test results
        sh moveSurefireReportsScript()
        def jdkRepository = "repository-jdk-$deployJdk".toString()
        jdkRepositoriesUsed.add(jdkRepository)
        withMaven(
          maven: maven,
          mavenOpts: mavenOpts,
          mavenLocalRepo: ".m2/$jdkRepository",
          jdk: "jdk-$deployJdk"
        ) {
          sh "${niceCmd}$MVN_CMD $mvnCommon -U -Pjenkins-deploy,publish deploy"
        }
        // Restore surefire-reports
        sh restoreSurefireReportsScript()
        // Clean any per-JDK repositories not used by this build.
        cleanupUnusedJdkRepositories()
      }
      // Make sure working tree not modified by deploy
      sh checkTreeUnmodifiedScriptDeploy(niceCmd)
    })
  }
}

def sonarQubeAnalysisSteps(projectDir, niceCmd, deployJdk, maven, mavenOpts, mvnCommon) {
  lock(
    label: "sonarqube-analysis",
    quantity: 1,
    priority: this.lockPriority,
    reason: "SonarQube analysis (JDK ${deployJdk})"
  ) {
    lock(
      label: "${Constants.STAGE_CONCURRENCY_LIMITER_PREFIX}${env.NODE_NAME}",
      quantity: 1,
      // SonarQube is a resource shared by all builds, so get a stage slot as soon as possible.
      // Uses a higher lock priority than any value of this.lockPriority (which are -1 and below).
      priority: 0,
      reason: "SonarQube analysis (JDK ${deployJdk})"
    ) {
      withTimeoutHandling(Timeouts.SONARQUBE_ANALYSIS_STEPS_TIMEOUT, {
        // Not doing shallow: sh "${niceCmd}git fetch --unshallow || true" // SonarQube does not currently support shallow fetch
        dir(projectDir) {
          withSonarQubeEnv(installationName: 'AO SonarQube') {
            long analysisTime = System.currentTimeMillis()
            def jdkRepository = "repository-jdk-$deployJdk".toString()
            if (!jdkRepositoriesUsed.contains(jdkRepository)) {
              throw new AssertionError("jdkRepository should have already been added to jdkRepositoriesUsed during Deploy: $jdkRepository")
            }
            withMaven(
              maven: maven,
              mavenOpts: mavenOpts,
              mavenLocalRepo: ".m2/$jdkRepository",
              jdk: "jdk-$deployJdk"
            ) {
              sh "${niceCmd}$MVN_CMD $mvnCommon -Dsonar.coverage.jacoco.xmlReportPaths=target/site/jacoco/jacoco.xml sonar:sonar"
            }
            def run = currentBuild.rawBuild
            // Only keep the most recent action
            run.getActions(ParametersAction)
              .findAll { it?.getParameter(Constants.SONAR_GIT_COMMIT) || it?.getParameter(Constants.SONAR_ANALYSIS_TIME) }
              .each { run.removeAction(it) }
            run = null // Do not try to serialize
            def gitCommit = sh(
              script: "${niceCmd}git rev-parse HEAD",
              returnStdout: true
            ).trim()
            def envAnalyzeNowReason = env[Constants.SONAR_ANALYZE_NOW_REASON]
            def params = [
              new StringParameterValue(Constants.SONAR_GIT_COMMIT, gitCommit),
              new StringParameterValue(Constants.SONAR_ANALYSIS_TIME, "${analysisTime}")
            ]
            def msg = "sonarQubeAnalysisSteps: saved: ${gitCommit} at ${analysisTime}"
            if (envAnalyzeNowReason != null) {
              params << new StringParameterValue(Constants.SONAR_ANALYZE_NOW_REASON, envAnalyzeNowReason)
              msg += " with analyze now reason \"${envAnalyzeNowReason}\""
            }
            run = currentBuild.rawBuild
            run.addAction(new ParametersAction(params))
            run.save()
            echo msg
          }
        }
      })
    }
  }
}

def qualityGateSteps() {
  // Not locking on STAGE_CONCURRENCY_LIMITER since this function is entirely controller-side (no calls to agent)
  withTimeoutHandling(Timeouts.QUALITY_GATE_STEPS_TIMEOUT, {
    waitForQualityGate(webhookSecretId: 'SONAR_WEBHOOK', abortPipeline: false)
  })
}

def analysisSteps() {
  lock(
    label: "${Constants.STAGE_CONCURRENCY_LIMITER_PREFIX}${env.NODE_NAME}",
    quantity: 1,
    priority: this.lockPriority,
    reason: "Analysis"
  ) {
    withTimeoutHandling(Timeouts.ANALYSIS_STEPS_TIMEOUT, {
      def tools = []
      tools << checkStyle(pattern: 'target/checkstyle-result.xml', skipSymbolicLinks: true)
      tools << java()
      tools << javaDoc()
      // Detect JUnit results from presence of surefire-reports directory
      if (fileExists('target/surefire-reports')) {
        tools << junitParser(pattern: 'target*/surefire-reports/TEST-*.xml', skipSymbolicLinks: true)
      }
      tools << mavenConsole()
      // php()
      // sonarQube(), // TODO: sonar-report.json not found
      tools << spotBugs(pattern: 'target/spotbugsXml.xml', skipSymbolicLinks: true)
      // taskScanner()
      recordIssues(
        aggregatingResults: true,
        skipPublishingChecks: true,
        sourceCodeEncoding: 'UTF-8',
        tools: tools
      )
    })
  }
}

def auditAdditionalBranchesWhen() {
  // Respect ossindexEnabled parameter
  if (!ossindexEnabled) {
    echo "auditAdditionalBranchesWhen: Skipping due to !param.ossindexEnabled"
    return false
  }
  // When has any value other than scmBranch, will run
  return scmAdditionalAuditBranches.any {it != scmBranch}
}

def auditAdditionalBranches() {
  def jdkRepository = "repository-jdk-$deployJdk".toString()
  if (!jdkRepositoriesUsed.contains(jdkRepository)) {
    throw new AssertionError("jdkRepository should have already been added to jdkRepositoriesUsed during Deploy: $jdkRepository")
  }
  // Build filtered list of which additional branches will be audited
  def branchesToDo = scmAdditionalAuditBranches.findAll {it != scmBranch}
  if (branchesToDo.empty) {
    throw new AssertionError('branchesToDo is empty, filtering inconsistent with auditAdditionalBranchesWhen()?')
  }
  lock(
    label: "${Constants.STAGE_CONCURRENCY_LIMITER_PREFIX}${env.NODE_NAME}",
    quantity: 1,
    priority: this.lockPriority,
    reason: "Audit Additional Branches (${branchesToDo.size() == 1 ? branchesToDo[0] : branchesToDo})"
  ) {
    withTimeoutHandling(Timeouts.AUDIT_RELEASE_BRANCH_STEPS_TIMEOUT, {
      dir('audit-release-branch') {
        branchesToDo.eachWithIndex { branchName, index ->
          dir(index.toString()) {
            // Do minimal shallow clone
            checkout scm: [$class: 'GitSCM',
              userRemoteConfigs: [[
                url: scmUrl,
                refspec: "+refs/heads/$branchName:refs/remotes/origin/$branchName"
              ]],
              branches: [[name: "refs/heads/$branchName"]],
              extensions: [
                [$class: 'CloneOption',
                  shallow: true,
                  depth: 1,
                  honorRefspec: true,
                  noTags: true
                ],
                [$class: 'SparseCheckoutPaths',
                  sparseCheckoutPaths: [
                    [path:'/.gitignore'],
                    [path:'/.gitmodules'],
                    [path:'/.mvn/'],
                    [path:(projectDir == '.') ? '/repository/' : "/${projectDir}/repository/"],
                    [path:(projectDir == '.') ? '/pom.xml' : "/${projectDir}/pom.xml"]
                  ]
                ],
                [$class: 'SubmoduleOption',
                  disableSubmodules: true
                ]
              ]
            ]
            sh "${niceCmd}git verify-commit HEAD"
            dir(projectDir) {
              // Note: publisherStrategy might be needed here if this nested build interferes with the overall build
              withMaven(
                maven: maven,
                mavenOpts: mavenOpts,
                mavenLocalRepo: "../../${(projectDir == '.') ? '' : '../'}.m2/$jdkRepository",
                jdk: "jdk-$deployJdk"
              ) {
                executeMavenWithAuditLogVerification(
                  true,
                  "${niceCmd}$MVN_CMD $mvnCommon -Dossindex.authId='sonatype-ossindex' -Dossindex.scope=runtime org.sonatype.ossindex.maven:ossindex-maven-plugin:audit"
                )
              }
            }
          }
        }
      }
    })
  }
}

def postFailure(failureEmailTo) {
  emailext(
    to: failureEmailTo,
    subject: "[Jenkins] ${currentBuild.fullDisplayName} build failed",
    body: "${env.BUILD_URL}console"
  )
}
