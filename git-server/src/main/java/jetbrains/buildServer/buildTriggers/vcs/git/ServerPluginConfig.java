

package jetbrains.buildServer.buildTriggers.vcs.git;

import com.jcraft.jsch.Proxy;
import java.io.File;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quartz.CronExpression;

/**
 * @author dmitry.neverov
 */
public interface ServerPluginConfig extends PluginConfig {

  /**
   * @return streaming threshold in megabytes (ensures it is a positive number)
   */
  int getStreamFileThresholdMb();

  int getFetchTimeoutSeconds();

  int getPushTimeoutSeconds();

  int getRepositoryStateTimeoutSeconds();

  int getPatchProcessIdleTimeoutSeconds();

  int getPruneTimeoutSeconds();

  String getFetchProcessJavaPath();


  @NotNull
  String getFetchProcessMaxMemory();

  String getGcProcessMaxMemory();

  @Nullable
  String getExplicitFetchProcessMaxMemory();

  @Nullable
  String getMaximumFetchProcessMaxMemory();

  float getFetchProcessMemoryMultiplyFactor();

  boolean isSeparateProcessForFetch();

  boolean isSeparateProcessForPatch();

  boolean isRunNativeGC();

  boolean isRunJGitGC();


  int getNativeGCQuotaMinutes();


  String getFetchClasspath();


  String getFetcherClassName();

  String getPatchClasspath();

  String getPatchBuilderClassName();

  public boolean passEnvToChildProcess();

  int getFixedSubmoduleCommitSearchDepth();


  long getMirrorExpirationTimeoutMillis();

  @NotNull
  List<String> getOptionsForSeparateProcess();

  /**
   * @return proxy for jsch of null if no proxy required
   */
  @Nullable
  Proxy getJschProxy();

  @NotNull
  String getMonitoringDirName();

  int getMonitoringExpirationTimeoutHours();

  long getMonitoringFileThresholdMillis();

  boolean alwaysCheckCiphers();

  boolean verboseGetContentLog();

  boolean verboseTreeWalkLog();

  int getMapFullPathRevisionCacheSize();

  long getConnectionRetryIntervalMillis();

  int getConnectionRetryAttempts();

  boolean ignoreFetchedCommits();

  @Nullable
  CronExpression getCleanupCronExpression();

  @NotNull
  Map<String, String> getFetcherProperties();

  int getHttpsSoLinger();

  int getListFilesTTLSeconds();

  @NotNull
  String getHttpConnectionFactory();

  @NotNull
  String getHttpConnectionSslProtocol();

  @NotNull
  List<String> getAmazonHosts();

  boolean useTagPackHeuristics();

  boolean analyzeTagsInPackHeuristics();

  boolean checkLabeledCommitIsInRemoteRepository();

  boolean failLabelingWhenPackHeuristicsFails();

  boolean persistentCacheEnabled();

  boolean logRemoteRefs();

  long getAccessTimeUpdateRateMinutes();

  boolean ignoreMissingRemoteRef();

  int getMergeRetryAttempts();

  boolean runInPlaceGc();

  int getRepackIdleTimeoutSeconds();

  @NotNull
  List<String> getRepackCommandArguments();

  int getPackRefsIdleTimeoutSeconds();

  boolean treatMissingBranchTipAsRecoverableError();

  boolean reportPerParentChangedFiles();

  /**
   * @return true if a merge commit parent without files in common with the merge commit should be reported
   * with the all files changed marker instead of the list of all the files of the merge commit
   */
  boolean reportAllFilesChangedForParentsWithoutCommonFiles();

  boolean shouldSetSubmoduleUserInAbsoluteUrls();

  @NotNull
  List<String> getRecoverableFetchErrorMessages();

  boolean fetchAllRefsEnabled();

  /**
   * @return true if collecting changes up to a state, or updating the local clone to it, fails with the recoverable error at once when the refs of the revisions
   * of the state missing after the selective fetch point to other commits in the remote repository, e.g. after a force push, rather than after fetching all refs,
   * see {@link FetchContext#failingFastOnMovedTips()}
   */
  boolean failFastOnMovedTips();

  /**
   * @return how long a revision of a ref tip which a fetch of all refs did not find in the remote repository fails collecting changes up to a state,
   * or updating the local clone to it, at once,
   * rather than after fetching all refs again, see {@link #failFastOnMovedTips()}; 0 or less disables it
   */
  long getMissingTipsCacheTtlMillis();

  /**
   * @return how many revisions which a fetch of all refs did not find are remembered at most, see {@link #getMissingTipsCacheTtlMillis()}
   */
  int getMissingTipsCacheSize();

  /**
   * @return how long updating the local clone to a state another node took waits for the write lock of the clone, at least 1 ms;
   * the update is skipped when another operation holds the lock or waits for it longer, see {@code GitClonesUpdater}
   */
  long getLocalCloneUpdateWriteLockTimeoutMillis();

  long repositoryWriteLockTimeout();

  boolean refreshObjectDatabaseAfterFetch();

  float fetchRemoteBranchesFactor();

  int fetchRemoteBranchesThreshold();

  /**
   * How many commits reachable from a ref in the local clone to look through for the revision this ref points to in a new
   * repository state. When the revision is found and the ref moved forward since the old state, the ref is not fetched, since
   * the clone already has the ref past that revision. The same limit applies to looking for the old revision among the commits
   * reachable from the new one, which tells that the ref moved forward.
   * 0 or less fetches the ref whenever the local ref does not point exactly to the revision.
   */
  int getRefTipReachabilityCheckMaxCommits();

  boolean isNoShowForcedUpdates();

  /**
   * Whether a push protects the ref it updates with a lease, so that the remote side rejects the update when the ref
   * no longer points to the revision it was based on. When off, the push is a plain one, which accepts such an
   * update silently if the ref was deleted or rewound meanwhile. Branch creation and cherry-pick promise their
   * callers that this never happens, so they push with the lease whatever the value is, see
   * {@link PushCommand#pushWithLease}.
   */
  boolean isPushWithLeaseEnabled();

  @NotNull
  Map<String, String> getGitTraceEnv();

  @NotNull
  Map<String, Long> getCustomRecoverableMessages();

  @NotNull
  List<String> getFailureStderrSubstrings();

  boolean downloadLfsObjectsForPatch();

  @NotNull
  List<String> getFetchDurationMetricRepos();

  @NotNull
  File getSslDir();

  Collection<String> getPrefixesToCollectOnlyHeads();

  boolean isGitMaintenanceAutoEnabled();

  boolean refreshCommitGraphIfCorrupted();

  default boolean shouldExecutePruneBeforeEveryFetch() { return false; }
}