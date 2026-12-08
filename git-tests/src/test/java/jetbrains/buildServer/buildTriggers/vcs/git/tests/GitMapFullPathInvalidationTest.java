package jetbrains.buildServer.buildTriggers.vcs.git.tests;

import java.io.File;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import jetbrains.buildServer.BaseTestCase;
import jetbrains.buildServer.buildTriggers.vcs.git.*;
import org.eclipse.jgit.lib.*;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.URIish;
import org.jetbrains.annotations.NotNull;
import org.mockito.Mockito;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import static org.assertj.core.api.BDDAssertions.then;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

@Test
public class GitMapFullPathInvalidationTest extends BaseTestCase {
  private ServerPluginConfig myConfig;
  private Repository myRepository;
  private RevisionsCache myCache;
  private GitMapFullPath myMapFullPath;
  private CommitLoaderImpl myLoader;
  private FetchCommand myFetchCommand;
  private URIish myFetchUri;
  private FetchSettings myFetchSettings;

  @BeforeMethod(alwaysRun = true)
  @Override
  protected void setUp() throws Exception {
    super.setUp();
    File repositoryDir = createTempDir();
    myConfig = Mockito.mock(ServerPluginConfig.class);
    when(myConfig.getMapFullPathRevisionCacheSize()).thenReturn(100);
    myRepository = Mockito.mock(Repository.class);
    when(myRepository.getDirectory()).thenReturn(repositoryDir);
    doThrow(new AssertionError("Cache invalidation must not enumerate repository refs")).when(myRepository).getAllRefs();
    myCache = new RevisionsCache(myConfig);
    myMapFullPath = new GitMapFullPath(myConfig, myCache);
    RepositoryManager repositoryManager = Mockito.mock(RepositoryManager.class);
    when(repositoryManager.getWriteLock(repositoryDir)).thenReturn(new ReentrantLock());
    GitRepoOperations operations = Mockito.mock(GitRepoOperations.class);
    myFetchCommand = Mockito.mock(FetchCommand.class);
    myFetchUri = new URIish("file:///local-repository");
    when(operations.fetchCommand(myFetchUri.toString())).thenReturn(myFetchCommand);
    myLoader = new CommitLoaderImpl(repositoryManager, operations, myMapFullPath, myConfig,
                                   Mockito.mock(FetchSettingsFactory.class), Mockito.mock(MissingTipsCache.class));
    myFetchSettings = new FetchSettings(Mockito.mock(AuthSettings.class), Collections.singletonList(new RefSpec("+refs/*:refs/*")));
  }

  public void fetch_without_cached_revisions_does_not_read_refs_or_objects() throws Exception {
    myLoader.fetch(myRepository, myFetchUri, myFetchSettings);

    Mockito.verify(myFetchCommand).fetch(myRepository, myFetchUri, myFetchSettings);
    Mockito.verify(myRepository, Mockito.never()).newObjectReader();
  }

  public void fetch_rechecks_only_cached_misses_and_persists_results() throws Exception {
    when(myConfig.persistentCacheEnabled()).thenReturn(true);
    try (Repository repository = FileRepositoryBuilder.create(myRepository.getDirectory())) {
      repository.create(true);
      String present = insertCommit(repository, "Commit cached as present").name();
      String fetched = insertCommit(repository, "Commit fetched after it was cached as missing").name();
      String missing = "0123456789abcdef0123456789abcdef01234567";
      CommitLoader lookup = Mockito.spy(myLoader);
      myMapFullPath.setCommitLoader(lookup);
      for (RevisionCacheType type : RevisionCacheType.values()) {
        RepositoryRevisionCache cache = myCache.getRepositoryCache(repository.getDirectory(), type);
        cache.saveRevision(present, true, cache.getResetCounter());
        cache.saveRevision(fetched, false, cache.getResetCounter());
        cache.saveRevision(missing, false, cache.getResetCounter());
      }

      myLoader.fetch(repository, myFetchUri, myFetchSettings);

      for (RevisionCacheType type : RevisionCacheType.values()) {
        RepositoryRevisionCache cache = myCache.getRepositoryCache(repository.getDirectory(), type);
        then(cache.hasRevision(present)).isTrue();
        then(cache.hasRevision(fetched)).isTrue();
        then(cache.hasRevision(missing)).isFalse();
        then(RepositoryRevisionCache.read(myConfig, repository.getDirectory(), type, 100)).isEqualTo(cache);
      }
      // the hint and commit caches share one lookup per revision, and absent objects are never parsed
      Mockito.verify(lookup, Mockito.times(1)).findCommit(repository, fetched);
      Mockito.verify(lookup, Mockito.never()).findCommit(repository, missing);
      Mockito.verify(lookup, Mockito.never()).findCommit(repository, present);
    }
  }

  @NotNull
  private static ObjectId insertCommit(@NotNull Repository repository, @NotNull String message) throws Exception {
    try (ObjectInserter inserter = repository.newObjectInserter()) {
      PersonIdent author = new PersonIdent("Test", "test@example.org");
      CommitBuilder commit = new CommitBuilder();
      commit.setTreeId(inserter.insert(new TreeFormatter()));
      commit.setAuthor(author);
      commit.setCommitter(author);
      commit.setMessage(message);
      ObjectId commitId = inserter.insert(commit);
      inserter.flush();
      return commitId;
    }
  }

  @DataProvider
  public Object[][] cacheWithPositiveEntry() {
    return new Object[][]{{false}, {true}};
  }

  @Test(dataProvider = "cacheWithPositiveEntry")
  public void fetch_rejects_stale_cache_writes_without_negative_entries(boolean cachePositiveEntry) throws Exception {
    Map<RevisionCacheType, Long> counters = new EnumMap<>(RevisionCacheType.class);
    for (RevisionCacheType type : RevisionCacheType.values()) {
      RepositoryRevisionCache cache = myCache.getRepositoryCache(myRepository.getDirectory(), type);
      counters.put(type, cache.getResetCounter());
      if (cachePositiveEntry) {
        cache.saveRevision("present", true, cache.getResetCounter());
      }
    }

    myLoader.fetch(myRepository, myFetchUri, myFetchSettings);

    for (RevisionCacheType type : RevisionCacheType.values()) {
      RepositoryRevisionCache cache = myCache.getRepositoryCache(myRepository.getDirectory(), type);
      cache.saveRevision("stale", false, counters.get(type));
      then(cache.hasRevision("stale")).isNull();
      if (cachePositiveEntry) {
        then(cache.hasRevision("present")).isTrue();
      }
    }
    Mockito.verify(myRepository, Mockito.never()).newObjectReader();
  }

  public void ignore_fetched_commits_clears_misses_without_lookups() throws Exception {
    when(myConfig.ignoreFetchedCommits()).thenReturn(true);
    for (RevisionCacheType type : RevisionCacheType.values()) {
      RepositoryRevisionCache cache = myCache.getRepositoryCache(myRepository.getDirectory(), type);
      cache.saveRevision("present", true, cache.getResetCounter());
      cache.saveRevision("missing", false, cache.getResetCounter());
    }

    myLoader.fetch(myRepository, myFetchUri, myFetchSettings);

    for (RevisionCacheType type : RevisionCacheType.values()) {
      RepositoryRevisionCache cache = myCache.getRepositoryCache(myRepository.getDirectory(), type);
      then(cache.hasRevision("present")).isTrue();
      then(cache.hasRevision("missing")).isNull();
    }
    Mockito.verify(myRepository, Mockito.never()).newObjectReader();
  }

  public void cached_revisions_are_checked_as_commits_without_reading_parent_history() throws Exception {
    try (Repository repository = FileRepositoryBuilder.create(myRepository.getDirectory())) {
      repository.create(true);
      ObjectId commitId;
      ObjectId tagId;
      ObjectId blobId;
      ObjectId missingParent = ObjectId.fromString("0123456789abcdef0123456789abcdef01234567");
      try (ObjectInserter inserter = repository.newObjectInserter()) {
        PersonIdent author = new PersonIdent("Test", "test@example.org");
        CommitBuilder commit = new CommitBuilder();
        commit.setTreeId(inserter.insert(new TreeFormatter()));
        commit.setParentId(missingParent);
        commit.setAuthor(author);
        commit.setCommitter(author);
        commit.setMessage("Commit whose parent is unavailable");
        commitId = inserter.insert(commit);
        TagBuilder tag = new TagBuilder();
        tag.setObjectId(commitId, Constants.OBJ_COMMIT);
        tag.setTag("tag");
        tag.setTagger(author);
        tag.setMessage("Tag of the cached commit");
        tagId = inserter.insert(tag);
        blobId = inserter.insert(Constants.OBJ_BLOB, new byte[]{1});
        inserter.flush();
      }
      RepositoryRevisionCache cache = myCache.getRepositoryCache(repository.getDirectory(), RevisionCacheType.COMMIT_CACHE);
      for (ObjectId id : new ObjectId[]{commitId, tagId, blobId, missingParent}) {
        cache.saveRevision(id.name(), false, cache.getResetCounter());
      }

      myLoader.fetch(repository, myFetchUri, myFetchSettings);

      then(cache.hasRevision(commitId.name())).isTrue();
      then(cache.hasRevision(tagId.name())).isTrue();
      then(cache.hasRevision(blobId.name())).isFalse();
      then(cache.hasRevision(missingParent.name())).isFalse();
    }
  }
}
