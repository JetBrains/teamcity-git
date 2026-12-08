

package jetbrains.buildServer.buildTriggers.vcs.git;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import jetbrains.buildServer.log.Loggers;
import jetbrains.buildServer.serverSide.*;
import jetbrains.buildServer.util.Disposable;
import jetbrains.buildServer.util.EventDispatcher;
import jetbrains.buildServer.util.NamedThreadFactory;
import jetbrains.buildServer.util.ThreadUtil;
import jetbrains.buildServer.util.executors.ExecutorsFactory;
import jetbrains.buildServer.vcs.*;
import org.jetbrains.annotations.NotNull;

public class GitClonesUpdater {
  private final ConcurrentHashMap<VcsRoot, RepositoryStateData> myScheduledForUpdate = new ConcurrentHashMap<>();
  private final GitVcsSupport myVcs;
  private final RepositoryManager myRepositoryManager;
  private volatile ExecutorService myExecutor;

  public GitClonesUpdater(@NotNull EventDispatcher<RepositoryStateListener> eventDispatcher,
                          @NotNull EventDispatcher<BuildServerListener> serverEventDispatcher,
                          @NotNull ServerResponsibility serverResponsibility,
                          @NotNull GitVcsSupport gitVcsSupport,
                          @NotNull RepositoryManager repositoryManager) {
    myVcs = gitVcsSupport;
    myRepositoryManager = repositoryManager;

    eventDispatcher.addListener(new RepositoryStateListenerAdapter() {
      @Override
      public void repositoryStateChanged(@NotNull final VcsRoot root,
                                         @NotNull final RepositoryState oldState,
                                         @NotNull final RepositoryState newState) {
        if (serverResponsibility.canCheckForChanges() && CurrentNodeInfo.getNodeId().equals(newState.getLastUpdatedBy())) return;

        if (!TeamCityProperties.getBooleanOrTrue("teamcity.git.localClones.updateIfNoCheckingForChangesResponsibility")) return;

        if (root.getVcsName().equals(Constants.VCS_NAME)) {
          if (myScheduledForUpdate.size() > TeamCityProperties.getInteger("teamcity.git.localClones.maxScheduledUpdates", 1000) && !myScheduledForUpdate.containsKey(root)) {
            Loggers.VCS.warn("Cannot schedule update of the local clone for: " + LogUtil.describe(root) + " because the number of already scheduled updates is too big");
            return;
          }

          myScheduledForUpdate.put(root, RepositoryStateFactory.toData(newState));
          synchronized (myScheduledForUpdate) {
            if (myExecutor == null) {
              myExecutor = ExecutorsFactory.newFixedDaemonExecutor("Git local clones updater",
                                                                   TeamCityProperties.getInteger("teamcity.git.localClones.maxParallelUpdateThreads", 2),
                                                                   TeamCityProperties.getInteger("teamcity.git.localClones.maxPoolSize", 2),
                                                                   TeamCityProperties.getInteger("teamcity.git.localClones.maxQueueSize", 5));
            }
          }
          if (myExecutor.isShutdown()) return;

          try {
            myExecutor.submit(GitClonesUpdater.this::processVcsRootsScheduledForUpdate);
          } catch (RejectedExecutionException ignored) {
            //if the exception occured it means there are already submitted tasks which will process our change, so we can ignore this exception
          }
        }
      }
    });

    serverEventDispatcher.addListener(new BuildServerAdapter() {
      @Override
      public void serverShutdown() {
        if (myExecutor != null) {
          ThreadUtil.shutdownGracefully(myExecutor, "Git local clones updater");
        }
      }
    });
  }

  private void processVcsRootsScheduledForUpdate() {
    Set<VcsRoot> vcsRoots = new HashSet<>(myScheduledForUpdate.keySet());
    for (VcsRoot root: vcsRoots) {
      RepositoryStateData state = myScheduledForUpdate.remove(root);
      if (state == null) continue;
      updateLocalClone(root, state);
    }
  }

  /**
   * Fetches the revisions of the state another node took into the local clone. The update fails at once rather than fetching all refs when the state is
   * out of date, see {@link FetchContext#failingFastOnMovedTips()}: nothing repeats it, the next state the clone is updated to comes with the next state change,
   * and collecting changes up to an out-of-date state on this node fetches what it needs itself
   */
  public void updateLocalClone(@NotNull VcsRoot root, @NotNull RepositoryStateData state) {
    OperationContext context = myVcs.createContext(root, "updating local clone");
    try {
      IOGuard.allowNetworkAndCommandLine(() -> {
        GitVcsRoot gitRoot = context.getGitRoot();
        Disposable threadName = NamedThreadFactory.patchThreadName("Updating local clone directory: " + gitRoot.getRepositoryDir() + " (" + gitRoot.getRepositoryFetchURL().toString() + ")");
        try {
          myRepositoryManager.runWithDisabledRemove(gitRoot.getRepositoryDir(), () -> {
            try {
              // the clone is checked without its write lock, and the lock is taken only to fetch; a timed attempt keeps the fair order of the lock,
              // so the update never goes ahead of the operations waiting for it, unlike tryLock() without a timeout
              new FetchContext(context, myVcs).withToRevisions(state.getBranchRevisions()).failingFastOnMovedTips()
                                              .fetchIfNoCommitsOrFail(context.getPluginConfig().getLocalCloneUpdateWriteLockTimeoutMillis());
            } catch (VcsOperationRejectedException e) {
              // another operation fetches into the clone or waits for it; updating the clone now is not that important
            } catch (Exception e) {
              throw context.wrapException(e);
            }
          });
        } finally {
          threadName.dispose();
        }
      });
    } catch (VcsException e) {
      Loggers.VCS.warnAndDebugDetails("Could not update local clone for: " + LogUtil.describe(root), e);
    } finally {
      context.close();
    }
  }
}