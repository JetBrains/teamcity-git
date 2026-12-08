

package jetbrains.buildServer.buildTriggers.vcs.git;

import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.util.Pair;
import java.io.IOException;
import java.net.URISyntaxException;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import jetbrains.buildServer.parameters.ReferencesResolverUtil;
import jetbrains.buildServer.serverSide.TeamCityProperties;
import jetbrains.buildServer.serverSide.impl.personal.PersonalPatchUtil;
import jetbrains.buildServer.util.Disposable;
import jetbrains.buildServer.util.NamedDaemonThreadFactory;
import jetbrains.buildServer.vcs.VcsException;
import jetbrains.buildServer.vcs.VcsRootEntry;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.transport.URIish;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import static com.intellij.openapi.util.text.StringUtil.isEmpty;
import static java.util.Collections.singleton;

/**
* @author kir
*/
public class GitMapFullPath {

  private static final Logger LOG = Logger.getInstance(GitMapFullPath.class.getName());
  private final ServerPluginConfig myConfig;
  private final RevisionsCache myCache;
  private CommitLoader myCommitLoader;

  public GitMapFullPath(@NotNull ServerPluginConfig config, @NotNull RevisionsCache cache) {
    myConfig = config;
    myCache = cache;
  }


  public void setCommitLoader(@NotNull CommitLoader commitLoader) {
    myCommitLoader = commitLoader;
  }


  @NotNull
  public Collection<String> mapFullPath(@NotNull OperationContext context, @NotNull VcsRootEntry rootEntry, @NotNull String path) throws VcsException {
    GitVcsRoot root = context.getGitRoot(rootEntry.getVcsRoot());
    if (LOG.isDebugEnabled())
      LOG.debug("MapFullPath root: " + LogUtil.describe(root) + ", path " + path);
    FullPath fullPath = new FullPath(path);
    if (repositoryContainsPath(context, root, fullPath) == RevisionCheckResult.CONTAINS_PATH) {
      return fullPath.getMappedPaths();
    } else {
      return Collections.emptySet();
    }
  }

  public enum RevisionCheckResult {
    DOES_NOT_CONTAIN_REVISION,
    DOES_NOT_CONTAIN_PATH,
    IO_ERROR,
    CONTAINS_PATH
  }

  @NotNull
  RevisionCheckResult repositoryContainsPath(@NotNull OperationContext context,
                                 @NotNull GitVcsRoot root,
                                 @NotNull FullPath path) throws VcsException {
    if (!path.isValid()) {
      LOG.warn("Invalid path: " + path);
      return RevisionCheckResult.DOES_NOT_CONTAIN_PATH;
    }

    try {
      if (path.containsHintRevision()) {
        // if full path has a hint revision, use it as it should rarely change and most likely will be cached
        // if hint revision is not found, the repositories are different
        if (!repositoryContainsRevision(context, root, path.getHintRevision(), RevisionCacheType.HINT_CACHE)) {
          return RevisionCheckResult.DOES_NOT_CONTAIN_REVISION;
        }

        // main revision might not yet be present in the repository, as we do not do fetch before the operation,
        // so just pushed revision is likely to be missing
        if (!TeamCityProperties.getBoolean("teamcity.git.mapFullPath.checkRevisionWhenHintRevisionIsFound") || !path.containsRevision()) {
          return RevisionCheckResult.CONTAINS_PATH;
        }
      }
      if (path.containsRevision()) {
        final boolean hasRevision = repositoryContainsRevision(context, root, path.getRevision(), RevisionCacheType.COMMIT_CACHE);
        return hasRevision ? RevisionCheckResult.CONTAINS_PATH : RevisionCheckResult.DOES_NOT_CONTAIN_REVISION;
      } else {
        final boolean urlsMatched = urlsMatch(root, path);
        return urlsMatched ? RevisionCheckResult.CONTAINS_PATH : RevisionCheckResult.DOES_NOT_CONTAIN_PATH;
      }
    } catch (IOException e) {
      LOG.error("Error while checking path suitability for root " + LogUtil.describe(root) + ", path: " + path.getPath(), e);
      return RevisionCheckResult.IO_ERROR;
    }
  }


  private boolean repositoryContainsRevision(@NotNull OperationContext context,
                                             @NotNull GitVcsRoot root,
                                             @NotNull String revision,
                                             @NotNull RevisionCacheType type) throws VcsException, IOException {
    Disposable threadName = NamedDaemonThreadFactory.patchThreadName("Looking for revision " + revision + " in repository: " + root.getRepositoryDir().getAbsolutePath());
    try {
      RepositoryRevisionCache repositoryCache = myCache.getRepositoryCache(root.getRepositoryDir(), type);
      long resetCounter = repositoryCache.getResetCounter();
      Boolean hasRevision = repositoryCache.hasRevision(revision);
      if (hasRevision != null) {
        if (LOG.isDebugEnabled())
          LOG.debug("RevisionCache hit: root " + LogUtil.describe(root) + (hasRevision ? " contains " : " doesn't contain ") + "revision " + revision);
        return hasRevision;
      } else {
        if (LOG.isDebugEnabled())
          LOG.debug("RevisionCache miss: root " + LogUtil.describe(root) + ", revision " + revision + ", lookup commit in repository");
        hasRevision = myCommitLoader.findCommit(context.getRepository(root), revision) != null;
        if (LOG.isDebugEnabled())
          LOG.debug("Root " + LogUtil.describe(root) + ", revision " + revision + (hasRevision ? " was found" : " wasn't found") + ", cache the result");
        repositoryCache.saveRevision(revision, hasRevision, resetCounter);
        return hasRevision;
      }
    } finally {
      threadName.dispose();
    }
  }


  private boolean urlsMatch(@NotNull GitVcsRoot root, @NotNull FullPath fullPath) {
    final String url = removeBranch(fullPath.getRepositoryUrl());
    if (url.isEmpty() && PersonalPatchUtil.isApplyChangeWhenVCSUnknown()) return true;

    final URIish uri;
    try {
      uri = new URIish(url);
    } catch (final URISyntaxException e) {
      if (ReferencesResolverUtil.containsReference(url)) {
        LOG.warn("Unresolved parameter in url " + url + ", root " + LogUtil.describe(root));
      } else {
        LOG.warnAndDebugDetails("Error while parsing VCS root url " + url + ", root " + LogUtil.describe(root), e);
      }
      return false;
    }

    final URIish settingsUrl = root.getRepositoryFetchURL().get();
    if (settingsUrl == null) {
      return false;
    }
    if (uri.getHost() == null && settingsUrl.getHost() != null || uri.getHost() != null && !uri.getHost().equals(settingsUrl.getHost())) {
      return false;
    }
    if (uri.getPort() != settingsUrl.getPort()) {
      return false;
    }
    if (uri.getPath() == null && settingsUrl.getPath() != null || uri.getPath() != null && !uri.getPath().equals(settingsUrl.getPath())) {
      return false;
    }

    return true;
  }

  @NotNull
  private String removeBranch(@NotNull final String url) {
    int branchSeparatorIndex = url.indexOf("#");
    return (branchSeparatorIndex > 0) ? url.substring(0, branchSeparatorIndex) : url;
  }

  public void invalidateRevisionsCache(@NotNull Repository db) {
    try {
      if (myConfig.ignoreFetchedCommits()) {
        myCache.resetNegativeEntries(db.getDirectory());
      } else {
        // Fetch holds the repository write lock. Limit lookups to cached misses instead of walking the fetched history.
        try (CachedMissLookup lookup = new CachedMissLookup(db)) {
          myCache.resetNegativeEntries(db.getDirectory(), lookup::containsCommit);
        }
      }
    } catch (IOException e) {
      LOG.warn("Error while resetting commits cache for repository " + db.getDirectory(), e);
    }
  }

  /**
   * Checks whether revisions cached as missing appeared in the clone after a fetch. Nearly all of them are still missing,
   * for example hints of other repositories, so one shared reader first checks object presence, which does not throw
   * on a miss, and only objects that exist are parsed to confirm they resolve to a commit. Results are reused across
   * the hint and commit caches of the repository.
   */
  private final class CachedMissLookup implements AutoCloseable {
    private final Repository myDb;
    private final Map<String, Boolean> myResults = new HashMap<>();
    private ObjectReader myReader;

    private CachedMissLookup(@NotNull Repository db) {
      myDb = db;
    }

    boolean containsCommit(@NotNull String revision) {
      return myResults.computeIfAbsent(revision, this::lookup);
    }

    private boolean lookup(@NotNull String revision) {
      if (!ObjectId.isId(revision))
        return false;
      try {
        if (myReader == null)
          myReader = myDb.newObjectReader();
        if (!myReader.has(ObjectId.fromString(revision)))
          return false;
      } catch (IOException e) {
        LOG.debug("Error while checking presence of revision " + revision + " in repository " + myDb.getDirectory() + ", look up the commit", e);
      }
      return myCommitLoader.findCommit(myDb, revision) != null;
    }

    @Override
    public void close() {
      if (myReader != null)
        myReader.close();
    }
  }


  //Format: <hint revision>-<git revision hash>|<repository url>|<file relative path>
  public static class FullPath {
    private final String myPath;
    private final int myFirstSeparatorIdx;
    private final int myLastSeparatorIdx;
    private final boolean myValid;
    private final String myRevision;
    private final String myHintRevision;

    public FullPath(@NotNull String path) {
      myPath = path;
      myFirstSeparatorIdx = path.indexOf("|");
      myLastSeparatorIdx = path.lastIndexOf("|");
      myValid = myFirstSeparatorIdx >= 0 && myLastSeparatorIdx > myFirstSeparatorIdx;
      Pair<String, String> revisions = parseRevisions();
      myHintRevision = revisions.first;
      myRevision = revisions.second;
    }

    private Pair<String, String> parseRevisions() {
      if (!myValid)
        return Pair.create(null, null);
      String revisions = myPath.substring(0, myFirstSeparatorIdx).trim();
      int idx = revisions.indexOf("-");
      if (idx <= 0)
        return Pair.create(null, revisions);
      return Pair.create(revisions.substring(0, idx), revisions.substring(idx + 1));
    }

    boolean isValid() {
      return myValid;
    }

    @NotNull
    String getRevision() {
      if (!myValid)
        throw new IllegalStateException("Invalid path " + myPath);
      return myRevision;
    }

    boolean containsRevision() {
      if (!myValid)
        throw new IllegalStateException("Invalid path " + myPath);
      return !isEmpty(myRevision);
    }

    @Nullable
    String getHintRevision() {
      return myHintRevision;
    }

    boolean containsHintRevision() {
      if (!myValid)
        throw new IllegalStateException("Invalid path " + myPath);
      return myHintRevision != null;
    }

    @NotNull
    String getRepositoryUrl() {
      return myPath.substring(myFirstSeparatorIdx + 1, myLastSeparatorIdx).trim();
    }

    @NotNull
    Collection<String> getMappedPaths() {
      return singleton(myPath.substring(myLastSeparatorIdx + 1).trim());
    }

    @NotNull
    public String getPath() {
      return myPath;
    }

    @Override
    public boolean equals(final Object o) {
      if (this == o) return true;
      if (!(o instanceof FullPath)) return false;
      final FullPath fullPath = (FullPath)o;
      return myPath.equals(fullPath.myPath);
    }

    @Override
    public int hashCode() {
      return myPath.hashCode();
    }
  }
}