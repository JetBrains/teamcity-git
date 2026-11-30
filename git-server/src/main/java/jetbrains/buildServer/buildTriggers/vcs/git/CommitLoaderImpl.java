

package jetbrains.buildServer.buildTriggers.vcs.git;

import com.google.common.annotations.VisibleForTesting;
import com.intellij.openapi.diagnostic.Logger;
import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import jetbrains.buildServer.util.CollectionsUtil;
import jetbrains.buildServer.util.ExceptionUtil;
import jetbrains.buildServer.util.StringUtil;
import jetbrains.buildServer.vcs.RevisionNotFoundException;
import jetbrains.buildServer.vcs.VcsException;
import jetbrains.buildServer.vcs.VcsOperationRejectedException;
import org.eclipse.jgit.errors.IncorrectObjectTypeException;
import org.eclipse.jgit.errors.MissingObjectException;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefDatabase;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.URIish;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import static java.util.Arrays.asList;

public class CommitLoaderImpl implements CommitLoader {

  static final Logger LOG = Logger.getInstance(CommitLoaderImpl.class.getName());
  public static final Logger PERFORMANCE_LOG = Logger.getInstance(CommitLoaderImpl.class.getName() + ".Performance");

  private final RepositoryManager myRepositoryManager;
  private final GitRepoOperations myGitRepoOperations;
  private final GitMapFullPath myMapFullPath;
  private final ServerPluginConfig myPluginConfig;
  private final FetchSettingsFactory myFetchSettingsFactory;
  private final MissingTipsCache myMissingTips;

  public CommitLoaderImpl(@NotNull RepositoryManager repositoryManager,
                          @NotNull GitRepoOperations gitRepoOperations,
                          @NotNull GitMapFullPath mapFullPath,
                          @NotNull ServerPluginConfig pluginConfig,
                          @NotNull FetchSettingsFactory fetchSettingsFactory,
                          @NotNull MissingTipsCache missingTips) {
    myRepositoryManager = repositoryManager;
    myGitRepoOperations = gitRepoOperations;
    myMapFullPath = mapFullPath;
    myPluginConfig = pluginConfig;
    myFetchSettingsFactory = fetchSettingsFactory;
    myMissingTips = missingTips;
    myMapFullPath.setCommitLoader(this);
  }

  @NotNull
  public RevCommit loadCommit(@NotNull OperationContext context,
                              @NotNull GitVcsRoot root,
                              @NotNull String revision) throws VcsException, IOException {
    String commitSHA = GitUtils.versionRevision(revision);
    Repository db = context.getRepository(root);
    ObjectId commitId = ObjectId.fromString(commitSHA);
    try {
      return getCommit(db, commitId);
    } catch (IOException ex) {
      //ignore error, will try to fetch
    }

    LOG.debug("Cannot find commit " + commitSHA + " in repository " + root.debugInfo() + ", fetch branch " + root.getRef());
    fetchBranchData(root, db);

    try {
      return getCommit(db, commitId);
    } catch (IOException e) {
      LOG.debug("Cannot find commit " + commitSHA + " in the branch " + root.getRef() +
                " of repository " + root.debugInfo() + ", fetch all branches");
      RefSpec spec = new RefSpec().setSourceDestination("refs/*", "refs/*").setForceUpdate(true);
      fetch(db, root.getRepositoryFetchURL().get(), new FetchSettings(root.getAuthSettings(), asList(spec)));
      try {
        return getCommit(db, commitId);
      } catch (IOException e1) {
        throw new RevisionNotFoundException("Cannot find commit " + commitSHA + " in repository " + root.debugInfo());
      }
    }
  }

  public void fetch(@NotNull Repository db,
                    @NotNull URIish fetchURI,
                    @NotNull FetchSettings settings) throws IOException, VcsException {
    File repositoryDir = db.getDirectory();
    assert repositoryDir != null : "Non-local repository";
    final long start = System.currentTimeMillis();

    ReentrantLock lock = myRepositoryManager.getWriteLock(repositoryDir);
    lock.lock();
    try {
      final long finish = System.currentTimeMillis();
      final long waitTime = finish - start;
      if (waitTime > 20000) {
        // if wait time was significant, report it in progress
        settings.getProgress().reportProgress("Waited for exclusive lock in cloned directory, wait time: " + waitTime + "ms");
      }
      PERFORMANCE_LOG.debug("[waitForWriteLock] repository: " + repositoryDir.getAbsolutePath() + ", took " + waitTime + "ms");
      doFetch(db, fetchURI, settings);
    } finally {
      lock.unlock();
    }
  }

  private void doFetch(@NotNull final Repository db,
                       @NotNull final URIish fetchURI,
                       @NotNull final FetchSettings settings) throws IOException, VcsException {
    if (settings.getRefSpecs().isEmpty()) return;

    Map<String, Ref> oldRefs = new HashMap<>(db.getAllRefs());
    myGitRepoOperations.fetchCommand(fetchURI.toString()).fetch(db, fetchURI, settings);
    if (myPluginConfig.refreshObjectDatabaseAfterFetch()) {
      db.getObjectDatabase().refresh();
    }
    Map<String, Ref> newRefs = new HashMap<>(db.getAllRefs());
    myMapFullPath.invalidateRevisionsCache(db, oldRefs, newRefs);
  }


  @NotNull
  private ReentrantLock acquireWriteLock(@NotNull File repo, long timeoutMillis) throws VcsException {
    final ReentrantLock lock = myRepositoryManager.getWriteLock(repo);
    if (timeoutMillis > 0) {
      try {
        if (lock.tryLock(timeoutMillis, TimeUnit.MILLISECONDS)) {
          return lock;
        }
        throw new VcsOperationRejectedException("Write lock timeout: failed to acquire lock in " + timeoutMillis + " ms for the Git clone directory: " + repo.getAbsolutePath());
      } catch (InterruptedException e) {
        throw new VcsException("Commit loader operation interrupted", e);
      }
    }
    lock.lock();
    return lock;
  }

  @NotNull
  private static Collection<RefCommit> findRefsToFetch(@NotNull OperationContext context,
                                                       @NotNull Repository db,
                                                       @NotNull Collection<RefCommit> revisions,
                                                       @NotNull Map<String, String> fromRevisions,
                                                       boolean checkTipRefs,
                                                       boolean throwErrors) throws VcsException {
    final Set<RefCommit> refsToFetch = new HashSet<>();

    Map<String, Ref> currentRefTips = Collections.emptyMap();
    if (checkTipRefs) {
      currentRefTips = loadCurrentRefTips(db, revisions);
    }

    try (RevWalk walk = new RevWalk(db)) {
      for (RefCommit r : revisions) {
        final String ref = GitUtils.expandRef(r.getRef());
        final String revNumber = GitUtils.versionRevision(r.getCommit());
        try {
          if (checkTipRefs && r.isRefTip() && !GitServerUtil.isTag(ref)) {
            // For the refs from the new ("to") state we check if these refs in the local clone point to the same revisions or to their descendants,
            // this is only done prior to determining if we need to fetch these refs selectively (hence checkTipRefs argument)
            if (!isLocalRefUpToDate(walk, currentRefTips.get(ref), fromRevisions.get(ref), revNumber,
                                    context.getPluginConfig().getRefTipReachabilityCheckMaxCommits()))
              refsToFetch.add(r);
          } else {
            // In all other cases we just check if revisions exist in the local clone
            // This is done for all refs from the old ("from") state and also for all refs from the "to" state
            // after selective fetch was done - as a last resort we will attempt to fetch all refs (not selectively)
            // to obtain revisions that are still missing
            walk.parseCommit(ObjectId.fromString(revNumber));
          }
        } catch (IncorrectObjectTypeException e) {
          LOG.warn("Ref " + ref + " points to a non-commit " + revNumber + " for " + context.getGitRoot().debugInfo());
        } catch (MissingObjectException e) {
          refsToFetch.add(r);
        } catch (Exception e) {
          LOG.warnAndDebugDetails("Unexpected exception while trying to parse commit " + revNumber,  e);
          refsToFetch.add(r);
        }
      }

      if (refsToFetch.isEmpty()) {
        return refsToFetch;
      }


      LOG.debug("Revisions missing in the local repository: " +
                refsToFetch.stream().map(e -> e.getRef() + ": " + e.getCommit()).collect(Collectors.joining(", ")) + " for " +
                context.getGitRoot().debugInfo());

      if (throwErrors) {
        final Set<String> missingTips =
          refsToFetch.stream().filter(RefCommit::isRefTip).map(e -> e.getRef() + ": " + e.getCommit()).collect(Collectors.toSet());

        if (missingTips.size() > 0) {
          final VcsException error = new VcsException("Revisions missing in the local repository: " + StringUtil.join(missingTips, ", "));
          error.setRecoverable(context.getPluginConfig().treatMissingBranchTipAsRecoverableError());
          throw error;
        }
      }
      return refsToFetch;
    }
  }

  /**
   * Tells whether the local ref needs no fetch for the revision the ref points to in the new state. That is the case when the
   * local ref points to the revision, and also when the local ref points to a descendant of the revision while the ref moved
   * forward between the old and the new state, i.e. the old revision is an ancestor of the new one: the ref of a busy remote
   * branch keeps moving forward, so by the time a caller holding an older state of the branch gets to the clone, another caller
   * has usually fetched the branch past that state already.
   * <p>
   * Any other change of the ref, a force push to an older commit or to a commit on another line of history, is fetched, so the
   * local ref follows the remote one: TeamCity pushes its own commits from this clone, and without a lease the push checks the
   * local ref against the commit the new one is based on. A ref missing from the old state, e.g. a branch created since then, is taken as unchanged:
   * a local ref pointing to a descendant of the revision needs no fetch, as the caller has no old revision to detect a force push
   * against. Several VCS roots share a clone, and the short-lived branches they track are usually fetched past the revision of a
   * caller's new state by another VCS root.
   *
   * @param walk the walk to look for the revisions with, it is reset before and after each search
   * @param localRef the ref in the local clone, null if the clone has no such ref
   * @param fromRevision the revision the ref points to in the old state, null if the ref is not in the old state
   * @param toRevision the revision the ref points to in the new state
   * @param maxCommitsToVisit how many commits to look through when searching for the revision among the commits reachable from the
   *                          local ref, and for the old revision among the commits reachable from the revision; 0 or less requires
   *                          the local ref to point exactly to the revision
   * @return true if the ref does not need a fetch
   * @throws IOException if the local ref points to an object that is missing from the clone or cannot be read
   */
  @VisibleForTesting
  public static boolean isLocalRefUpToDate(@NotNull RevWalk walk,
                                           @Nullable Ref localRef,
                                           @Nullable String fromRevision,
                                           @NotNull String toRevision,
                                           int maxCommitsToVisit) throws IOException {
    if (localRef == null) return false;
    final ObjectId localRevId = localRef.getObjectId();
    if (localRevId == null) return false;
    if (localRevId.getName().equals(toRevision)) return true;
    if (maxCommitsToVisit <= 0 || !ObjectId.isId(toRevision) || fromRevision != null && !ObjectId.isId(fromRevision)) return false;

    final ObjectId toRevisionId = ObjectId.fromString(toRevision);
    // first check whether the toRevision is reachable from the local ref, and if it is not then we need to run fetch
    if (!isReachable(walk, localRevId, toRevisionId, maxCommitsToVisit)) return false;

    // the toRevision is reachable, but we need to check whether there was a force push which might cause a
    // branch reset to some older commits, because in this case we need to update the local ref
    // for this we'll try to go from the toRevision to fromRevision and if fromRevision is not reachable, then we need to fetch

    // without the old revision there is nothing to detect a force push against
    if (fromRevision == null || fromRevision.equals(toRevision)) return true; // definitely not a force push

    return isReachable(walk, toRevisionId, ObjectId.fromString(fromRevision), maxCommitsToVisit);
  }

  /**
   * @return true if the target commit is among the first maxCommitsToVisit commits reachable from the start commit, the start included
   */
  private static boolean isReachable(@NotNull RevWalk walk, @NotNull ObjectId start, @NotNull ObjectId target, int maxCommitsToVisit) throws IOException {
    // a commit missing from the clone cannot be reachable, and the history of a missing start commit cannot be walked
    if (!walk.getObjectReader().has(target) || !walk.getObjectReader().has(start)) return false;

    walk.reset();
    try {
      walk.markStart(walk.parseCommit(start));
      int visited = 0;
      RevCommit commit;
      while (visited < maxCommitsToVisit && (commit = walk.next()) != null) {
        if (commit.equals(target)) return true;
        visited++;
      }
      return false;
    } finally {
      walk.reset();
    }
  }

  /**
   * @return the revisions of the old ("from") state by the full ref name
   */
  @NotNull
  private static Map<String, String> getFromRevisions(@NotNull Collection<RefCommit> revisions) {
    final Map<String, String> result = new HashMap<>();
    for (RefCommit r : revisions) {
      if (!r.isRefTip()) {
        result.put(GitUtils.expandRef(r.getRef()), GitUtils.versionRevision(r.getCommit()));
      }
    }
    return result;
  }

  /**
   * @return true if the ref of the missing tip points to another commit in the remote repository. A missing tag, a ref gone from the remote repository
   * or a ref still pointing to the missing commit, e.g. when the selective fetch could not update the local ref, are not moved: fetching all refs can find them.
   */
  private static boolean isMovedTip(@NotNull RefCommit tip, @NotNull Map<String, Ref> remoteRefs) {
    String ref = GitUtils.expandRef(tip.getRef());
    if (GitServerUtil.isTag(ref)) return false;
    Ref remoteRef = remoteRefs.get(ref);
    ObjectId remoteRevision = remoteRef == null ? null : remoteRef.getObjectId();
    return remoteRevision != null && !remoteRevision.name().equals(GitUtils.versionRevision(tip.getCommit()));
  }

  /**
   * @return true if the ref of the missing tip, a tag included, points to it in the remote repository: the commit is there now, whatever an earlier fetch of all refs
   * did not find. The commit of the ref is the one a state has for it, see {@link GitServerUtil#getRevision(Ref)}: a tag is compared by the commit it is peeled to
   */
  private static boolean isInItsRemoteRef(@NotNull RefCommit tip, @NotNull Map<String, Ref> remoteRefs) {
    Ref remoteRef = remoteRefs.get(GitUtils.expandRef(tip.getRef()));
    if (remoteRef == null || remoteRef.getObjectId() == null) return false;
    return GitServerUtil.getRevision(remoteRef).equals(GitUtils.versionRevision(tip.getCommit()));
  }

  /**
   * @param remoteRefs the refs of the remote repository to tell the moved tips by, see {@link #isMovedTip}
   * @param fetchTags whether the fetch of all refs would fetch the tags
   * @return true if some ref tips are missing after the selective fetch and fetching all refs would find none of them in the refs of the state: either a recent fetch
   * of all refs into the clone did not find the revision, see {@link MissingTipsCache}, or the ref of the tip points to another commit. A tip whose ref points to it,
   * see {@link #isInItsRemoteRef}, is left to the fetch of all refs even if remembered, e.g. after its deleted branch was pushed again
   */
  private boolean isFetchOfAllRefsUseless(@NotNull File repositoryDir,
                                          @NotNull Collection<RefCommit> missingRevisions,
                                          @NotNull Map<String, Ref> remoteRefs,
                                          boolean fetchTags) {
    boolean tipMissing = false;
    for (RefCommit r : missingRevisions) {
      if (!r.isRefTip()) continue;
      tipMissing = true;
      if (isInItsRemoteRef(r, remoteRefs)) return false;
      if (myMissingTips.isMissing(repositoryDir, GitUtils.versionRevision(r.getCommit()), fetchTags)) continue;
      if (isMovedTip(r, remoteRefs)) continue;
      return false;
    }
    return tipMissing;
  }

  /**
   * Remembers the revisions of the ref tips which the fetch of all refs did not find, see {@link MissingTipsCache}
   * @param missingRevisions the revisions missing after the fetch of all refs
   */
  private void rememberMissingTips(@NotNull File repositoryDir, @NotNull Collection<RefCommit> missingRevisions, boolean tagsFetched) {
    for (RefCommit r : missingRevisions) {
      if (r.isRefTip()) myMissingTips.rememberMissing(repositoryDir, GitUtils.versionRevision(r.getCommit()), tagsFetched);
    }
  }

  @NotNull
  private static String describeMissingTips(@NotNull Collection<RefCommit> missingRevisions) {
    return CollectionsUtil.asString(missingRevisions.stream().filter(RefCommit::isRefTip).map(r -> r.getRef() + ": " + r.getCommit()).collect(Collectors.toList()), 10);
  }

  private static @NotNull Map<String, Ref> loadCurrentRefTips(@NotNull Repository db, @NotNull Collection<RefCommit> revisions) {
    Map<String, Ref> allRefsMap = new HashMap<>();
    try {
      List<String> refTips = new ArrayList<>();
      RefDatabase refDatabase = db.getRefDatabase();
      for (RefCommit r: revisions) {
        final String ref = GitUtils.expandRef(r.getRef());
        if (r.isRefTip() && !GitServerUtil.isTag(ref)) {
          refTips.add(ref);
        }
      }

      if (!refTips.isEmpty()) {
        allRefsMap.putAll(refDatabase.exactRef(refTips.toArray(new String[0])));
      }
    } catch (IOException e) {
      LOG.warnAndDebugDetails("Unexpected exception while trying to load refs from the local clone: " + db.getDirectory().getAbsolutePath(), e);
    }
    return allRefsMap;
  }

  public void loadCommits(@NotNull OperationContext context,
                          @NotNull URIish fetchURI,
                          @NotNull Collection<RefCommit> revisions,
                          @NotNull Supplier<Map<String, Ref>> remoteRefsSupplier) throws IOException, VcsException {
    loadCommits(context, fetchURI, revisions, remoteRefsSupplier, TimeUnit.SECONDS.toMillis(context.getPluginConfig().repositoryWriteLockTimeout()), false);
  }

  public boolean isFetchNeeded(@NotNull OperationContext context, @NotNull Collection<RefCommit> revisions) throws VcsException {
    if (revisions.isEmpty()) return false;

    return !findRefsToFetch(context, context.getRepository(), revisions, getFromRevisions(revisions), true, false).isEmpty();
  }

  public void loadCommits(@NotNull OperationContext context,
                          @NotNull URIish fetchURI,
                          @NotNull Collection<RefCommit> revisions,
                          @NotNull Supplier<Map<String, Ref>> remoteRefsSupplier,
                          long writeLockTimeoutMillis,
                          boolean failFastOnMovedTips) throws IOException, VcsException {
    if (revisions.isEmpty()) return;

    final Repository db = context.getRepository();
    final File repositoryDir = db.getDirectory();
    assert repositoryDir != null : "Non-local repository";

    // the old state revisions are needed by the checks of the tips from the new state, including the ones made on the refs left to fetch
    final Map<String, String> fromRevisions = getFromRevisions(revisions);
    Collection<RefCommit> refsToFetch = findRefsToFetch(context, db, revisions, fromRevisions, true, false);
    if (refsToFetch.isEmpty()) return;

    final long start = System.currentTimeMillis();
    final ReentrantLock lock = acquireWriteLock(repositoryDir, writeLockTimeoutMillis);
    try {
      final long finish = System.currentTimeMillis();
      final long waitTime = finish - start;
      if (waitTime > 20000) {
        // if wait time was significant, report it in progress
        context.getProgress().reportProgress("Waited for exclusive lock in cloned directory, wait time: " + waitTime + "ms");
      }
      PERFORMANCE_LOG.debug("[waitForWriteLock] repository: " + repositoryDir.getAbsolutePath() + ", took " + waitTime + "ms");

      refsToFetch = findRefsToFetch(context, db, refsToFetch, fromRevisions, true, false);
      if (refsToFetch.isEmpty()) return;

      final boolean includeTags = context.getGitRoot().isReportTags();
      FetchSettings settings = myFetchSettingsFactory.getFetchSettings(context, refsToFetch, revisions, remoteRefsSupplier.get().keySet(), includeTags);
      doFetch(db, fetchURI, settings);

      refsToFetch = findRefsToFetch(context, db, refsToFetch, fromRevisions, false, false);
      if (refsToFetch.isEmpty()) return;

      final boolean fetchAllRefsDisabled = !context.getPluginConfig().fetchAllRefsEnabled();
      if (fetchAllRefsDisabled && refsToFetch.stream().noneMatch(RefCommit::isRefTip)) return;
      final boolean fetchTags = includeTags || !fetchAllRefsDisabled;

      // the selective fetch brought the current tips of the refs: a tip still missing whose ref points to another commit is no longer in its ref, e.g. after a force push,
      // so the state is out of date, and the caller takes a new one when it repeats the operation after the recoverable error rather than fetching all refs;
      // when the error is not recoverable, nothing repeats the operation, and fetching all refs can still find the revision through another ref.
      // The same holds for a tip which a recent fetch of all refs did not find, e.g. of a deleted ref: the ref it was pushed to since is not in the state either
      final boolean movedTipsFailFast = failFastOnMovedTips &&
                                        context.getPluginConfig().treatMissingBranchTipAsRecoverableError() &&
                                        context.getPluginConfig().failFastOnMovedTips();
      if (movedTipsFailFast && isFetchOfAllRefsUseless(repositoryDir, refsToFetch, remoteRefsSupplier.get(), fetchTags)) {
        LOG.info("Not fetching all refs, the state is out of date and is to be taken anew: the missing revisions of the ref tips " + describeMissingTips(refsToFetch) +
                 " are no longer in their refs or a recent fetch of all refs did not find them, for " + context.getGitRoot().debugInfo());
        findRefsToFetch(context, db, refsToFetch, fromRevisions, false, true); // throws the error for the missing tips
      }

      settings = myFetchSettingsFactory.getFetchSettings(context, fetchTags);
      doFetch(db, fetchURI, settings);
      refsToFetch = findRefsToFetch(context, db, refsToFetch, fromRevisions, false, false);
      rememberMissingTips(repositoryDir, refsToFetch, fetchTags);
      findRefsToFetch(context, db, refsToFetch, fromRevisions, false, true);
    } catch (Throwable t) {
      if (t instanceof VcsException) throw t;
      if (t.getCause() instanceof VcsException) throw (VcsException)t.getCause();
      ExceptionUtil.rethrowAsRuntimeException(t);
    } finally {
      lock.unlock();
    }
  }

  @NotNull
  public RevCommit getCommit(@NotNull Repository repository, @NotNull ObjectId commitId) throws IOException {
    final long start = System.currentTimeMillis();
    RevWalk walk = new RevWalk(repository);
    try {
      return walk.parseCommit(commitId);
    } finally {
      walk.close();
      final long finish = System.currentTimeMillis();
      if (PERFORMANCE_LOG.isDebugEnabled()) {
        PERFORMANCE_LOG.debug(
          "[RevWalk.parseCommit] repository=" + repository.getDirectory().getAbsolutePath() + ", commit=" + commitId.name() + ", took: " +
          (finish - start) + "ms");
      }
    }
  }

  @Nullable
  public RevCommit findCommit(@NotNull Repository r, @NotNull String sha) {
    try {
      return getCommit(r, ObjectId.fromString(sha));
    } catch (Exception e) {
      return null;
    }
  }

  private void fetchBranchData(@NotNull GitVcsRoot root, @NotNull Repository repository)
    throws VcsException, IOException {
    final String refName = GitUtils.expandRef(root.getRef());
    RefSpec spec = new RefSpec().setSource(refName).setDestination(refName).setForceUpdate(true);
    fetch(repository, root.getRepositoryFetchURL().get(), new FetchSettings(root.getAuthSettings(), asList(spec)));
  }
}