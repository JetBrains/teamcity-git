

package jetbrains.buildServer.buildTriggers.vcs.git.tests;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;
import jetbrains.buildServer.BaseTestCase;
import jetbrains.buildServer.TestLogger;
import jetbrains.buildServer.WaitForAssertions;
import jetbrains.buildServer.buildTriggers.vcs.git.*;
import jetbrains.buildServer.serverSide.BuildServerListener;
import jetbrains.buildServer.serverSide.ServerPaths;
import jetbrains.buildServer.serverSide.ServerResponsibility;
import jetbrains.buildServer.serverSide.TeamCityProperties;
import jetbrains.buildServer.ssh.VcsRootSshKeyManager;
import jetbrains.buildServer.util.EventDispatcher;
import jetbrains.buildServer.util.FileUtil;
import jetbrains.buildServer.util.TestFor;
import jetbrains.buildServer.util.ThreadUtil;
import jetbrains.buildServer.util.cache.ResetCacheHandler;
import jetbrains.buildServer.vcs.*;
import org.apache.log4j.Level;
import org.assertj.core.data.MapEntry;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.MergeResult;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.errors.MissingObjectException;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.RepositoryBuilder;
import org.eclipse.jgit.merge.MergeStrategy;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.URIish;
import org.jetbrains.annotations.NotNull;
import org.mockito.Mockito;
import org.testng.SkipException;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import static java.util.Arrays.asList;
import static jetbrains.buildServer.buildTriggers.vcs.git.tests.GitSupportBuilder.gitSupport;
import static jetbrains.buildServer.buildTriggers.vcs.git.tests.GitTestUtil.copyRepository;
import static jetbrains.buildServer.buildTriggers.vcs.git.tests.GitTestUtil.dataFile;
import static jetbrains.buildServer.buildTriggers.vcs.git.tests.VcsRootBuilder.vcsRoot;
import static jetbrains.buildServer.util.Util.map;
import static jetbrains.buildServer.vcs.RepositoryStateData.createVersionState;
import static junit.framework.Assert.*;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.BDDAssertions.then;
import static org.testng.AssertJUnit.fail;

@SuppressWarnings({"ResultOfMethodCallIgnored", "ArraysAsListWithZeroOrOneArgument"})
@Test
public class CollectChangesTest extends BaseRemoteRepositoryTest {

  private PluginConfigBuilder myConfig;
  private File myRepo;
  private TestLogger myLogger;
  private final List<GitVcsSupport> mySupports = new ArrayList<>(); // disposed after each test, preparing for collecting changes starts threads

  public CollectChangesTest() {
    super("repo.git", "TW-43643-1", "TW-43643-2", "repo_with_tags", "TW-64455-no_second_fetch_if_from_revision_missing_1", "TW-64455-no_second_fetch_if_from_revision_missing_2");
  }


  @BeforeMethod
  public void setUp() throws Exception {
    super.setUp();
    myLogger = new TestLogger();
    myLogger.setLogLevel(Level.INFO);
    myConfig = new PluginConfigBuilder(new ServerPaths(myTempFiles.createTempDir().getAbsolutePath()));
    myRepo = getRemoteRepositoryDir("repo.git");
  }

  @AfterMethod(alwaysRun = true)
  public void disposeSupports() {
    mySupports.forEach(GitVcsSupport::dispose);
    mySupports.clear();
  }


  @Test(dataProvider = "doFetchInSeparateProcess", dataProviderClass = FetchOptionsDataProvider.class)
  public void testCollectBuildChanges(boolean fetchInSeparateProcess) throws Exception {
    myConfig.setSeparateProcessForFetch(fetchInSeparateProcess);
    GitVcsSupport support = git();
    VcsRoot root = vcsRoot().withFetchUrl(myRepo).build();

    List<ModificationData> changes = support.collectChanges(root, "2276eaf76a658f96b5cf3eb25f3e1fda90f6b653", "ad4528ed5c84092fdbe9e0502163cf8d6e6141e7", CheckoutRules.DEFAULT);
    assertEquals(2, changes.size());

    ModificationData mod_97442a = changes.get(1);
    then(mod_97442a.getVersion()).isEqualTo("97442a720324a0bd092fb9235f72246dc8b345bc");
    then(mod_97442a.getDescription()).isEqualTo("The second commit\n");
    then(mod_97442a.getChanges()).extracting("type", "fileName")
      .containsOnly(tuple(VcsChange.Type.ADDED, "dir/a.txt"),
                    tuple(VcsChange.Type.ADDED, "dir/b.txt"),
                    tuple(VcsChange.Type.ADDED, "dir/tr.txt"));

    ModificationData mod_ad4528 = changes.get(0);
    then(mod_ad4528.getVersion()).isEqualTo("ad4528ed5c84092fdbe9e0502163cf8d6e6141e7");
    then(mod_ad4528.getDescription()).isEqualTo("more changes\n");
    assertEquals(3, mod_ad4528.getChanges().size());
    then(mod_ad4528.getChanges()).extracting("type", "fileName")
      .containsOnly(tuple(VcsChange.Type.CHANGED, "dir/a.txt"),
                    tuple(VcsChange.Type.ADDED, "dir/c.txt"),
                    tuple(VcsChange.Type.REMOVED, "dir/tr.txt"));
  }


  @Test(dataProvider = "doFetchInSeparateProcess", dataProviderClass = FetchOptionsDataProvider.class)
  public void testConcurrentCollectBuildChanges(boolean fetchInSeparateProcess) throws Throwable {
    myConfig.setSeparateProcessForFetch(fetchInSeparateProcess);
    final GitVcsSupport support = git();
    final List<Throwable> errors = Collections.synchronizedList(new ArrayList<Throwable>());

    final VcsRoot root = vcsRoot().withFetchUrl(myRepo).build();

    Runnable r1 = new Runnable() {
      public void run() {
        try {
          List<ModificationData> changes = support.collectChanges(root, "2276eaf76a658f96b5cf3eb25f3e1fda90f6b653", "ad4528ed5c84092fdbe9e0502163cf8d6e6141e7", CheckoutRules.DEFAULT);
          then(changes).hasSize(2);
          ModificationData mod_97442a = changes.get(1);
          then(mod_97442a.getVersion()).isEqualTo("97442a720324a0bd092fb9235f72246dc8b345bc");
          then(mod_97442a.getDescription()).isEqualTo("The second commit\n");
          then(mod_97442a.getChanges()).extracting("type", "fileName")
            .containsOnly(tuple(VcsChange.Type.ADDED, "dir/a.txt"),
                          tuple(VcsChange.Type.ADDED, "dir/b.txt"),
                          tuple(VcsChange.Type.ADDED, "dir/tr.txt"));

          ModificationData mod_ad4528 = changes.get(0);
          then(mod_ad4528.getVersion()).isEqualTo("ad4528ed5c84092fdbe9e0502163cf8d6e6141e7");
          then(mod_ad4528.getDescription()).isEqualTo("more changes\n");
          assertEquals(3, mod_ad4528.getChanges().size());
          then(mod_ad4528.getChanges()).extracting("type", "fileName")
            .containsOnly(tuple(VcsChange.Type.CHANGED, "dir/a.txt"),
                          tuple(VcsChange.Type.ADDED, "dir/c.txt"),
                          tuple(VcsChange.Type.REMOVED, "dir/tr.txt"));
        } catch (Throwable e) {
          errors.add(e);
        }
      }
    };

    Runnable r2 = new Runnable() {
      public void run() {
        try {
          then(support.collectChanges(root, "ee886e4adb70fbe3bdc6f3f6393598b3f02e8009", "f3f826ce85d6dad25156b2d7550cedeb1a422f4c", CheckoutRules.DEFAULT))
            .hasSize(2);
        } catch (Throwable e) {
          errors.add(e);
        }
      }
    };

    Runnable r3 = new Runnable() {
      public void run() {
        try {
          List<ModificationData> changes = support.collectChanges(root, "ad4528ed5c84092fdbe9e0502163cf8d6e6141e7", "f3f826ce85d6dad25156b2d7550cedeb1a422f4c", CheckoutRules.DEFAULT);
          then(changes).hasSize(3);
          ModificationData mod_f3f826 = changes.get(0);
          then(mod_f3f826.getVersion()).isEqualTo("f3f826ce85d6dad25156b2d7550cedeb1a422f4c");
          then(mod_f3f826.getDescription()).isEqualTo("merge commit\n");
          then(mod_f3f826.getChanges()).extracting("type", "fileName")
            .containsOnly(tuple(VcsChange.Type.REMOVED, "dir/a.txt"),
                          tuple(VcsChange.Type.CHANGED, "dir/b.txt"),
                          tuple(VcsChange.Type.ADDED, "dir/q.txt"));

          ModificationData mod_ee886e = changes.get(1);
          then(mod_ee886e.getDescription()).isEqualTo("b-mod, d-add\n");
          then(mod_ee886e.getVersion()).isEqualTo("ee886e4adb70fbe3bdc6f3f6393598b3f02e8009");
          then(mod_ee886e.getChanges()).extracting("type", "fileName")
            .containsOnly(tuple(VcsChange.Type.CHANGED, "dir/b.txt"),
                          tuple(VcsChange.Type.ADDED, "dir/d.txt"));


          ModificationData mod_6fce8f = changes.get(2);
          then(mod_6fce8f.getDescription()).isEqualTo("a-mod, c-rm\n");
          then(mod_6fce8f.getVersion()).isEqualTo("6fce8fe45550eb72796704a919dad68dc44be44a");
          then(mod_6fce8f.getChanges()).extracting("type", "fileName")
            .containsOnly(tuple(VcsChange.Type.CHANGED, "dir/a.txt"),
                          tuple(VcsChange.Type.REMOVED, "dir/c.txt"));
        } catch (Throwable e) {
          errors.add(e);
        }
      }
    };

    Runnable r4 = new Runnable() {
      public void run() {
        try {
          String unknown = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
          then(support.collectChanges(root, unknown, "f3f826ce85d6dad25156b2d7550cedeb1a422f4c", CheckoutRules.DEFAULT)).isEmpty();
        } catch (Throwable e) {
          errors.add(e);
        }
      }
    };

    BaseTestCase.runAsyncAndFailOnException(1, r1, r2, r3, r4);

    if (!errors.isEmpty()) {
      throw errors.get(0);
    }
  }


  @Test
  public void collect_changes_should_understand_revisions_with_timestamps() throws Exception {
    VcsRoot root = vcsRoot().withFetchUrl(myRepo).build();
    List<ModificationData> changes = git().collectChanges(root,
                                                          GitUtils.makeVersion("2276eaf76a658f96b5cf3eb25f3e1fda90f6b653", 1237391915000L),
                                                          GitUtils.makeVersion("ee886e4adb70fbe3bdc6f3f6393598b3f02e8009", 1238085489000L),
                                                          CheckoutRules.DEFAULT);
    then(changes).extracting("version")
      .containsOnly("97442a720324a0bd092fb9235f72246dc8b345bc",
                    "ad4528ed5c84092fdbe9e0502163cf8d6e6141e7",
                    "ee886e4adb70fbe3bdc6f3f6393598b3f02e8009");
  }


  @TestFor(issues = "TW-30485")
  public void collect_changes_between_states_should_understand_revisions_with_timestamps() throws Exception {
    VcsRoot root = vcsRoot().withBranch("refs/heads/master").withFetchUrl(myRepo).build();
    RepositoryStateData stateInOldFormat = RepositoryStateData.createSingleVersionState(GitUtils.makeVersion("2c7e90053e0f7a5dd25ea2a16ef8909ba71826f6", 1286183770000L));
    RepositoryStateData stateInNewFormat = createVersionState("refs/heads/master", map("refs/heads/master", "465ad9f630e451b9f2b782ffb09804c6a98c4bb9"));
    List<ModificationData> changes = git().getCollectChangesPolicy().collectChanges(root, stateInOldFormat, stateInNewFormat, CheckoutRules.DEFAULT);
    then(changes).extracting("version")
      .containsOnly("5711cbfe566b6c92e331f95d4b236483f4532eed",
                    "465ad9f630e451b9f2b782ffb09804c6a98c4bb9");
  }


  public void all_changes_should_have_parents() throws Exception {
    GitVcsSupport support = git();
    VcsRoot root = vcsRoot().withFetchUrl(myRepo).build();
    List<ModificationData> changes = support.collectChanges(root, "2276eaf76a658f96b5cf3eb25f3e1fda90f6b653", "ee886e4adb70fbe3bdc6f3f6393598b3f02e8009", CheckoutRules.DEFAULT);
    then(changes).extracting("version", "parentRevisions")
      .containsOnly(tuple("ee886e4adb70fbe3bdc6f3f6393598b3f02e8009", asList("ad4528ed5c84092fdbe9e0502163cf8d6e6141e7")),
                    tuple("ad4528ed5c84092fdbe9e0502163cf8d6e6141e7", asList("97442a720324a0bd092fb9235f72246dc8b345bc")),
                    tuple("97442a720324a0bd092fb9235f72246dc8b345bc", asList("2276eaf76a658f96b5cf3eb25f3e1fda90f6b653")));
  }

  public void collect_changes_limit() throws Exception {
    setInternalProperty("teamcity.git.collectChanges.maxChanges", "2");
    GitVcsSupport support = git();
    VcsRoot root = vcsRoot().withFetchUrl(myRepo).build();
    List<ModificationData> changes = support.collectChanges(root, "2276eaf76a658f96b5cf3eb25f3e1fda90f6b653", "ee886e4adb70fbe3bdc6f3f6393598b3f02e8009", CheckoutRules.DEFAULT);
    then(changes).hasSize(2);
    then(changes).extracting("version").containsOnly("ee886e4adb70fbe3bdc6f3f6393598b3f02e8009", "ad4528ed5c84092fdbe9e0502163cf8d6e6141e7");

    setInternalProperty("teamcity.git.collectChanges.maxChanges", "100000");
    changes = support.collectChanges(root, "2276eaf76a658f96b5cf3eb25f3e1fda90f6b653", "ee886e4adb70fbe3bdc6f3f6393598b3f02e8009", CheckoutRules.DEFAULT);
    then(changes).hasSize(3);
    then(changes).extracting("version").containsOnly("ee886e4adb70fbe3bdc6f3f6393598b3f02e8009", "ad4528ed5c84092fdbe9e0502163cf8d6e6141e7", "97442a720324a0bd092fb9235f72246dc8b345bc");
  }


  public void collect_changes_after_cache_reset() throws Exception {
    GitVcsSupport git = git();
    VcsRoot root = vcsRoot().withFetchUrl(myRepo).build();
    git.collectChanges(root, "2c7e90053e0f7a5dd25ea2a16ef8909ba71826f6", "465ad9f630e451b9f2b782ffb09804c6a98c4bb9", CheckoutRules.DEFAULT);

    ServerPluginConfig config = myConfig.build();
    MirrorManager mirrorManager = new MirrorManagerImpl(config, new HashCalculatorImpl(), new RemoteRepositoryUrlInvestigatorImpl());
    RepositoryManager repositoryManager = new RepositoryManagerImpl(config, mirrorManager);
    ResetCacheHandler resetHandler = new GitResetCacheHandler(repositoryManager, new GcErrors());
    for (String cache : resetHandler.listCaches())
      resetHandler.resetCache(cache);

    try {
      git.collectChanges(root, "2c7e90053e0f7a5dd25ea2a16ef8909ba71826f6", "465ad9f630e451b9f2b782ffb09804c6a98c4bb9", CheckoutRules.DEFAULT);
    } catch (VcsException e) {
      fail("Reset of caches breaks repository");
    }
  }


  public void test_collect_changes_between_states() throws IOException, VcsException {
    VcsRoot root = vcsRoot().withFetchUrl(myRepo).build();
    GitVcsSupport git = git();
    RepositoryStateData fromState = createVersionState("master", map("master", "ad4528ed5c84092fdbe9e0502163cf8d6e6141e7"));
    RepositoryStateData toState = createVersionState("master", map("master", "3b9fbfbb43e7edfad018b482e15e7f93cca4e69f",
                                                                                       "personal-branch2", "3df61e6f11a5a9b919cb3f786a83fdd09f058617"));
    List<ModificationData> changes = git.getCollectChangesPolicy().collectChanges(root, fromState, toState, CheckoutRules.DEFAULT);
    then(changes).extracting("version")
      .containsOnly("3b9fbfbb43e7edfad018b482e15e7f93cca4e69f",
                    "3df61e6f11a5a9b919cb3f786a83fdd09f058617",
                    "e7f491963fbc5c96a27e4169b97746a5a7f83870",
                    "1391281d33a83a7205f2f05d3eb64c349c636e87",
                    "f3f826ce85d6dad25156b2d7550cedeb1a422f4c",
                    "ee886e4adb70fbe3bdc6f3f6393598b3f02e8009",
                    "6fce8fe45550eb72796704a919dad68dc44be44a");
  }


  public void start_using_full_branch_name_as_default_branch_name() throws Exception {
    VcsRoot root = vcsRoot().withFetchUrl(myRepo).build();
    RepositoryStateData from = createVersionState("master", map("master", "ad4528ed5c84092fdbe9e0502163cf8d6e6141e7"));
    RepositoryStateData to = createVersionState("refs/heads/master", map("refs/heads/master", "3b9fbfbb43e7edfad018b482e15e7f93cca4e69f"));
    List<ModificationData> changes = git().getCollectChangesPolicy().collectChanges(root, from, to, CheckoutRules.DEFAULT);
    then(changes).extracting("version")
      .containsOnly("3b9fbfbb43e7edfad018b482e15e7f93cca4e69f",
                    "f3f826ce85d6dad25156b2d7550cedeb1a422f4c",
                    "ee886e4adb70fbe3bdc6f3f6393598b3f02e8009",
                    "6fce8fe45550eb72796704a919dad68dc44be44a");
  }


  @TestFor(issues = "TW-23781")
  public void collect_changes_between_repositories_with_different_urls_and_branches() throws Exception {
    File forkDir = myTempFiles.createTempDir();
    copyRepository(myRepo, forkDir);
    VcsRoot root1 = vcsRoot().withFetchUrl(myRepo).withBranch("master").build();
    VcsRoot root2 = vcsRoot().withFetchUrl(forkDir).withBranch("patch-tests").build();
    RepositoryStateData state1 = createVersionState("refs/heads/master", map("refs/heads/master", "465ad9f630e451b9f2b782ffb09804c6a98c4bb9"));
    RepositoryStateData state2 = createVersionState("refs/heads/patch-tests", map("refs/heads/patch-tests", "27de3d118ca320d3a8a08320ff05aa0567996590"));
    List<ModificationData> changes = git().getCollectChangesPolicy().collectChanges(root1, state1, root2, state2, CheckoutRules.DEFAULT);
    then(changes).extracting("version")
      .containsOnly("27de3d118ca320d3a8a08320ff05aa0567996590",
                    "d1a88fd33c516c1b607db75eb62244b2ea495c42",
                    "37c371a6db0acefc77e3be99d16a44413e746591",
                    "b5d65401a4e8a09b80b8d73ca4392f1913e99ff5",
                    "592c5bcee6d906482177a62a6a44efa0cff9bbc7",
                    "1837cf38309496165054af8bf7d62a9fe8997202",
                    "049a98762a29677da352405b27b3d910cb94eb3b",
                    "7e916b0edd394d0fca76456af89f4ff7f7f65049",
                    "0dd03338d20d2e8068fbac9f24899d45d443df38",
                    "70dbcf426232f7a33c7e5ebdfbfb26fc8c467a46",
                    "a894d7d58ffde625019a9ecf8267f5f1d1e5c341");
  }


  @TestFor(issues = "TW-29798")
  public void do_not_do_fetch_per_branch() throws Exception {
    VcsRoot root = vcsRoot().withFetchUrl(myRepo)
      .withBranch("master")
      .withReportTags(true)
      .build();

    //setup fetcher with counter
    ServerPluginConfig config = myConfig.build();
    GitSupportBuilder gitSupportBuilder = gitSupport().withPluginConfig(myConfig);
    FetchCommandCountDecorator fetchCounter = new FetchCommandCountDecorator(gitSupportBuilder.getDefaultFetchCommand());
    GitVcsSupport git = gitSupportBuilder.withFetchCommand(fetchCounter).build();

    RepositoryStateData state = git.getCurrentState(root);
    RepositoryStateData s1 = createVersionState("refs/heads/master", map("refs/heads/master", state.getBranchRevisions().get("refs/heads/master")));//has a single branch
    RepositoryStateData s2 = createVersionState("refs/heads/master", state.getBranchRevisions());//has many branches

    git.getCollectChangesPolicy().collectChanges(root, s1, s2, CheckoutRules.DEFAULT);
    assertEquals(fetchCounter.getFetchCount(), 1);

    FileUtil.delete(config.getCachesDir());
    fetchCounter.resetFetchCounter();

    git.getCollectChangesPolicy().collectChanges(root, s2, s1, CheckoutRules.DEFAULT);
    assertEquals(fetchCounter.getFetchCount(), 1);
  }

  @Test
  @TestFor(issues = "http://youtrack.jetbrains.com/issue/TW-29798#comment=27-537697")
  public void fetch_should_fail_if_remote_repository_does_not_have_some_branches() throws Exception {
    setInternalProperty("teamcity.git.failLoadCommitsIfRemoteBranchMissing", "true");
    VcsRoot root = vcsRoot().withFetchUrl(myRepo)
      .withBranch("master")
      .withReportTags(true)
      .build();

    //setup fetcher with a counter
    ServerPluginConfig config = myConfig.build();
    GitSupportBuilder gitSupportBuilder = gitSupport().withPluginConfig(myConfig);
    FetchCommandCountDecorator fetchCounter = new FetchCommandCountDecorator(gitSupportBuilder.getDefaultFetchCommand());
    GitVcsSupport git = gitSupportBuilder.withFetchCommand(fetchCounter).build();

    RepositoryStateData state = git.getCurrentState(root);
    RepositoryStateData s1 = createVersionState("refs/heads/master", map("refs/heads/master", state.getBranchRevisions().get("refs/heads/master")));//has a single branch
    Map<String, String> branches = new HashMap<String, String>(state.getBranchRevisions());
    branches.put("refs/heads/unknown.branch", branches.get(state.getDefaultBranchName()));//unknown branch that points to a commit that exists in remote repo
    RepositoryStateData s2 = createVersionState("refs/heads/master", branches);//has many branches, some of them don't exist in remote repository

    git.getCollectChangesPolicy().collectChanges(root, s2, s1, CheckoutRules.DEFAULT); // no failure if 'fromState' contains non-existing branch
    assertEquals(fetchCounter.getFetchCount(), 1);

    FileUtil.delete(config.getCachesDir());
    fetchCounter.resetFetchCounter();

    try {
      git.getCollectChangesPolicy().collectChanges(root, s1, s2, CheckoutRules.DEFAULT);
      fail("Changes collection was expected to fail because 'toState' contains non-existing branch");
    } catch (VcsException e) {
      //expected
    }
  }

  @Test
  public void fetch_should_not_fail_if_remote_repository_does_not_have_some_branches() throws Exception {
    VcsRoot root = vcsRoot().withFetchUrl(myRepo)
                            .withBranch("master")
                            .withReportTags(true)
                            .build();

    //setup fetcher with a counter
    ServerPluginConfig config = myConfig.build();
    GitSupportBuilder gitSupportBuilder = gitSupport().withPluginConfig(myConfig);
    FetchCommandCountDecorator fetchCounter = new FetchCommandCountDecorator(gitSupportBuilder.getDefaultFetchCommand());
    GitVcsSupport git = gitSupportBuilder.withFetchCommand(fetchCounter).build();

    RepositoryStateData state = git.getCurrentState(root);
    RepositoryStateData s1 = createVersionState("refs/heads/master", map("refs/heads/master", state.getBranchRevisions().get("refs/heads/master")));//has a single branch
    Map<String, String> branches = new HashMap<String, String>(state.getBranchRevisions());
    branches.put("refs/heads/unknown.branch", branches.get(state.getDefaultBranchName()));//unknown branch that points to a commit that exists in remote repo
    RepositoryStateData s2 = createVersionState("refs/heads/master", branches);//has many branches, some of them don't exist in remote repository

    git.getCollectChangesPolicy().collectChanges(root, s2, s1, CheckoutRules.DEFAULT); // no failure if 'fromState' contains non-existing branch
    assertEquals(fetchCounter.getFetchCount(), 1);

    FileUtil.delete(config.getCachesDir());
    fetchCounter.resetFetchCounter();

    git.getCollectChangesPolicy().collectChanges(root, s1, s2, CheckoutRules.DEFAULT);
    assertEquals(fetchCounter.getFetchCount(), 1);
  }

  @Test(enabled = false)
  @TestFor(issues = "TW-64494")
  public void fetch_should_not_retrieve_all_tags_if_we_decided_to_fetch_all_specs() throws Exception {
    myConfig.setSeparateProcessForFetch(false);

    final File fetchUrl = getRemoteRepositoryDir("repo_with_tags");
    VcsRoot root = vcsRoot().withFetchUrl(fetchUrl)
      .withBranch("master")
      .withReportTags(false)
      .build();

    GitVcsSupport git = gitSupport().withPluginConfig(myConfig).build();
    RepositoryStateData curState = git.getCurrentState(root); // also fetches repository

    URIish uri = new URIish(fetchUrl.getCanonicalPath());

    File dir = git.getRepositoryManager().getMirrorDir(uri.toString());
    then(dir).isDirectory();

    checkCommitNotFetched(git, uri, "74577c15655ab221af62663d8977a2d083aca952");

    Map<String, String> branches = new HashMap<>(curState.getBranchRevisions());
    branches.put("refs/heads/unknown.branch", "xxx"); //unknown branch that points to some non existing commit
    RepositoryStateData newState = createVersionState("refs/heads/master", branches);

    try {
      git.getCollectChangesPolicy().collectChanges(root, curState, newState, CheckoutRules.DEFAULT);
    } catch (VcsException e) {
      // this is ok, since our revision for unknown.branch is fake
    }

    checkCommitNotFetched(git, uri, "74577c15655ab221af62663d8977a2d083aca952");
  }

  private void checkCommitNotFetched(final GitVcsSupport git, final URIish uri, String sha) throws Exception {
    try (Repository repo = git.getRepositoryManager().openRepository(uri)) {
      try (RevWalk walk = new RevWalk(repo)) {
        try {
          RevCommit commit = walk.parseCommit(ObjectId.fromString(sha));
          then(commit).isNull(); // we did not ask for tags, so there should not be this commit in our local clone
        } catch (MissingObjectException e) {
          // this is expected
        }
      }
    }
  }

  @DataProvider(name = "separateProcess,newConnectionForPrune")
  public static Object[][] createData() {
    return new Object[][] {
      new Object[] { Boolean.TRUE, Boolean.TRUE },
      new Object[] { Boolean.TRUE, Boolean.FALSE },
      new Object[] { Boolean.FALSE, Boolean.TRUE },
      new Object[] { Boolean.FALSE, Boolean.FALSE }
    };
  }

  @TestFor(issues = {"TW-36080", "TW-35700"})
  @Test(dataProvider = "separateProcess,newConnectionForPrune")
  public void branch_turned_into_dir(boolean fetchInSeparateProcess, boolean newConnectionForPrune) throws Exception {
    myConfig.setSeparateProcessForFetch(fetchInSeparateProcess).setNewConnectionForPrune(newConnectionForPrune);
    VcsRoot root = vcsRoot().withFetchUrl(myRepo)
      .withBranch("master")
      .build();
    RepositoryStateData s1 = createVersionState("refs/heads/master",
                                                map("refs/heads/master", "f3f826ce85d6dad25156b2d7550cedeb1a422f4c",
                                                    "refs/heads/patch-tests", "a894d7d58ffde625019a9ecf8267f5f1d1e5c341"));
    RepositoryStateData s2 = createVersionState("refs/heads/master",
                                                map("refs/heads/master", "3b9fbfbb43e7edfad018b482e15e7f93cca4e69f",
                                                    "refs/heads/patch-tests", "a894d7d58ffde625019a9ecf8267f5f1d1e5c341"));

    git().getCollectChangesPolicy().collectChanges(root, s1, s2, CheckoutRules.DEFAULT);

    //rename refs/heads/patch-tests to refs/heads/patch-tests/a and make it point to commit not yet fetched by TC, so the fetch is required
    Repository r = new RepositoryBuilder().setGitDir(myRepo).build();
    r.getRefDatabase().newRename("refs/heads/patch-tests", "refs/heads/patch-tests/a").rename();
    RefUpdate refUpdate = r.updateRef("refs/heads/patch-tests/a");
    refUpdate.setForceUpdate(true);
    refUpdate.setNewObjectId(ObjectId.fromString("39679cc440c83671fbf6ad8083d92517f9602300"));
    refUpdate.update();

    RepositoryStateData s3 = createVersionState("refs/heads/master",
                                                map("refs/heads/master", "3b9fbfbb43e7edfad018b482e15e7f93cca4e69f",
                                                    "refs/heads/patch-tests/a", "39679cc440c83671fbf6ad8083d92517f9602300"));
    git().getCollectChangesPolicy().collectChanges(root, s2, s3, CheckoutRules.DEFAULT);
  }

  public void tag_turned_into_dir() throws Exception {
    VcsRoot root = vcsRoot().withFetchUrl(myRepo)
                            .withBranch("master")
                            .build();
    RepositoryStateData s1 = createVersionState("refs/heads/master",
                                                map("refs/heads/master", "f3f826ce85d6dad25156b2d7550cedeb1a422f4c",
                                                    "refs/heads/patch-tests", "a894d7d58ffde625019a9ecf8267f5f1d1e5c341"));
    RepositoryStateData s2 = createVersionState("refs/heads/master",
                                                map("refs/heads/master", "3b9fbfbb43e7edfad018b482e15e7f93cca4e69f",
                                                    "refs/heads/patch-tests", "a894d7d58ffde625019a9ecf8267f5f1d1e5c341"));

    git().getCollectChangesPolicy().collectChanges(root, s1, s2, CheckoutRules.DEFAULT);

    //rename refs/heads/patch-tests to refs/heads/patch-tests/a and make it point to commit not yet fetched by TC, so the fetch is required
    Repository r = new RepositoryBuilder().setGitDir(myRepo).build();
    r.getRefDatabase().newRename("refs/heads/patch-tests", "refs/heads/patch-tests/a").rename();
    RefUpdate refUpdate = r.updateRef("refs/heads/patch-tests/a");
    refUpdate.setForceUpdate(true);
    refUpdate.setNewObjectId(ObjectId.fromString("39679cc440c83671fbf6ad8083d92517f9602300"));
    refUpdate.update();

    RepositoryStateData s3 = createVersionState("refs/heads/master",
                                                map("refs/heads/master", "3b9fbfbb43e7edfad018b482e15e7f93cca4e69f",
                                                    "refs/heads/patch-tests/a", "39679cc440c83671fbf6ad8083d92517f9602300"));
    git().getCollectChangesPolicy().collectChanges(root, s2, s3, CheckoutRules.DEFAULT);
  }


  @TestFor(issues = "TW-36653")
  public void comma_in_branch_name() throws Exception {
    VcsRoot root = vcsRoot().withFetchUrl(myRepo).build();

    File brokenRef = new File(myRepo, "refs" + File.separator + "heads" + File.separator + "aaa,bbb");
    brokenRef.getParentFile().mkdirs();
    FileUtil.writeFileAndReportErrors(brokenRef, "2c7e90053e0f7a5dd25ea2a16ef8909ba71826f6\n");

    RepositoryStateData s1 = createVersionState("refs/heads/master", map("refs/heads/master", "2c7e90053e0f7a5dd25ea2a16ef8909ba71826f6"));
    RepositoryStateData s2 = createVersionState("refs/heads/master", map("refs/heads/master", "465ad9f630e451b9f2b782ffb09804c6a98c4bb9",
                                                                         "refs/heads/aaa,bbb", "2c7e90053e0f7a5dd25ea2a16ef8909ba71826f6"));

    git().getCollectChangesPolicy().collectChanges(root, s1, s2, CheckoutRules.DEFAULT);//no error
  }


  @TestFor(issues = "TW-29770")
  public void collect_changes_with_branch_pointing_to_a_non_commit() throws Exception {
    if (TeamCityProperties.getBoolean("teamcity.git.nativeOperationsEnabled")) {
      throw new SkipException("The test is not compatible with native git");
    }
    //setup remote repo with a branch pointing to a non commit
    VcsRoot root = vcsRoot().withFetchUrl(myRepo).build();

    File brokenRef = new File(myRepo, "refs" + File.separator + "heads" + File.separator + "broken_branch");
    brokenRef.getParentFile().mkdirs();
    FileUtil.writeFileAndReportErrors(brokenRef, "1fefad14fba39ac378e4e345e295fa1f90e343ae\n");//it's a tree, not a commit

    RepositoryStateData state1 = createVersionState("refs/heads/master",
                                                    map("refs/heads/master", "2c7e90053e0f7a5dd25ea2a16ef8909ba71826f6",
                                                        "refs/heads/broken_branch", "1fefad14fba39ac378e4e345e295fa1f90e343ae"));
    RepositoryStateData state2 = createVersionState("refs/heads/master",
                                                    map("refs/heads/master", "465ad9f630e451b9f2b782ffb09804c6a98c4bb9",
                                                        "refs/heads/broken_branch", "1fefad14fba39ac378e4e345e295fa1f90e343ae"));

    //collect changes in this repo, no exception should be thrown
    git().getCollectChangesPolicy().collectChanges(root, state1, state2, CheckoutRules.DEFAULT);
  }


  @TestFor(issues = {"TW-41943", "TW-46600"})
  @Test(enabled = false) /* jGit v5 does not fail on broken encoding */
  public void collect_changes_with_broken_commit_encoding() throws Exception {
    myLogger.enableDebug();//TW-46600 happens only when debug is enabled
    VcsRoot root = vcsRoot().withFetchUrl(myRepo).build();

    RepositoryStateData state1 = createVersionState("refs/heads/master",
                                                    map("refs/heads/master", "465ad9f630e451b9f2b782ffb09804c6a98c4bb9"));
    RepositoryStateData state2 = createVersionState("refs/heads/master", map("refs/heads/master", "465ad9f630e451b9f2b782ffb09804c6a98c4bb9",
                                                                             "refs/heads/brokenEncoding", "b0799af24940ea316efd2985b5c5c10b47875abd"));
    List<ModificationData> changes = git().getCollectChangesPolicy().collectChanges(root, state1, state2, CheckoutRules.DEFAULT);
    ModificationData commit = changes.get(0);
    assertEquals("Cannot parse commit message due to unknown commit encoding 'brokenEncoding'", commit.getDescription());
  }


  @TestFor(issues = "TW-43643")
  @Test
  public void should_fetch_all_refs_when_commit_not_found() throws Exception {
    File repo = getRemoteRepositoryDir("TW-43643-1");

    VcsRoot rootBranch1 = vcsRoot().withFetchUrl(repo).withBranch("branch1").build();
    //clone repository on server
    RepositoryStateData s1 = RepositoryStateData.createVersionState("refs/heads/branch1", "b56875abce7e1488991223c29ed14cc26ec4b786");
    RepositoryStateData s2 = RepositoryStateData.createVersionState("refs/heads/branch1", "22d8a6d243915cb9f878a0ef95a0999bb5f56715");
    git().getCollectChangesPolicy().collectChanges(rootBranch1, s1, s2, CheckoutRules.DEFAULT);

    //update remote repository: branch1 is removed, branch2 is added
    File updatedRepo = getRemoteRepositoryDir("TW-43643-2");
    FileUtil.delete(repo);
    repo.mkdirs();
    FileUtil.copyDir(updatedRepo, repo);

    //delete clone on server to emulate git gc which prunes the '22d8a6d243915cb9f878a0ef95a0999bb5f56715'
    //commit unreachable from branches (tags are not fetched by default)
    MirrorManagerImpl mirrors = new MirrorManagerImpl(myConfig.build(), new HashCalculatorImpl(), new RemoteRepositoryUrlInvestigatorImpl());
    File cloneOnServer = mirrors.getMirrorDir(repo.getCanonicalPath());
    FileUtil.delete(cloneOnServer);

    //collect changes in master to clone the repository
    VcsRoot rootMaster = vcsRoot().withFetchUrl(repo).withBranch("master").build();
    RepositoryStateData s3 = RepositoryStateData.createVersionState("refs/heads/master", "b56875abce7e1488991223c29ed14cc26ec4b786");
    RepositoryStateData s4 = RepositoryStateData.createVersionState("refs/heads/master", "ea5bd5a6e37ac1592fb1c4864bb38cbce95fa93a");
    git().getCollectChangesPolicy().collectChanges(rootMaster, s3, s4, CheckoutRules.DEFAULT);

    //clone on the server doesn't contain the commit branch1 was pointing to:
    Repository repository = new RepositoryBuilder().setGitDir(cloneOnServer).setBare().build();
    then(repository.hasObject(ObjectId.fromString("22d8a6d243915cb9f878a0ef95a0999bb5f56715"))).isFalse();

    //but we we collect changes between branch1 and branch2 we should fetch all
    //available refs, get the '22d8a6d243915cb9f878a0ef95a0999bb5f56715' reachable from tag
    //and report changes:
    VcsRoot rootBranch2 = vcsRoot().withFetchUrl(repo).withBranch("branch2").build();
    RepositoryStateData s5 = RepositoryStateData.createVersionState("refs/heads/branch2", "bc979d0e5bc0e6030a9db27c75004e6eb8cdb961");
    List<ModificationData> changes = gitSupport().withPluginConfig(myConfig.setFetchAllRefsEnabled(true)).build().getCollectChangesPolicy().collectChanges(rootBranch1, s2, rootBranch2, s5, CheckoutRules.DEFAULT);
    then(changes).extracting("version").containsExactly("bc979d0e5bc0e6030a9db27c75004e6eb8cdb961");
  }

  @Test
  public void branch_namespace_conflict_prune_test() throws Exception {
    setInternalProperty("teamcity.git.nativeOperationsEnabled", "true");
    myConfig.setSeparateProcessForFetch(true);
    File repo = copyRepository(myTempFiles, dataFile("repo_for_fetch.2.personal"), "repo.git");

    AtomicBoolean updateRepo = new AtomicBoolean(false);
    //this hook will remove ref in remote repository just before fetch
    GitVcsSupport git = gitSupport().withPluginConfig(myConfig).withBeforeFetchHook(() -> {
      if (updateRepo.get()) {
        FileUtil.delete(repo);
        try {
          copyRepository(dataFile("repo_for_fetch.2.namespace"), repo);
        } catch (IOException e) {
          throw new RuntimeException(e);
        }
      }
    }).build();

    VcsRoot root = vcsRoot().withFetchUrl(repo).build();
    RepositoryStateData s0 = createVersionState("refs/heads/master",
                                                map("refs/heads/master", "add81050184d3c818560bdd8839f50024c188586",
                                                    "refs/heads/personal", "add81050184d3c818560bdd8839f50024c188586"));
    RepositoryStateData s1 = createVersionState("refs/heads/master",
                                                map("refs/heads/master", "add81050184d3c818560bdd8839f50024c188586",
                                                    "refs/heads/personal", "d47dda159b27b9a8c4cee4ce98e4435eb5b17168"));
    //init repo on server:
    git.getCollectChangesPolicy().collectChanges(root, s0, s1, CheckoutRules.DEFAULT);

    RepositoryStateData s2 = createVersionState("refs/heads/master",
                                                map("refs/heads/master", "bba7fbcc200b4968e6abd2f7d475dc15306cafc6",
                                                    "refs/heads/personal", "d47dda159b27b9a8c4cee4ce98e4435eb5b17168"));
    //refs/heads/personal ref disappears from remote repo:
    updateRepo.set(true);

    //changes collecting doesn't fail
    git.getCollectChangesPolicy().collectChanges(root, s1, s2, CheckoutRules.DEFAULT);

    RepositoryStateData state = git.getCurrentState(root);
    Map<String, String> resultRevisions = state.getBranchRevisions();
    MirrorManagerImpl mirrors = new MirrorManagerImpl(myConfig.build(), new HashCalculatorImpl(), new RemoteRepositoryUrlInvestigatorImpl());
    File cloneOnServer = mirrors.getMirrorDir(repo.getCanonicalPath());

    assertEquals(new HashMap<String, String>() {{
      put("refs/heads/master", "103f747f6f4e4e29e131a0782c7beb4b84d4cd35");
      put("refs/heads/personal/namespace", "bba7fbcc200b4968e6abd2f7d475dc15306cafc6");
    }}, resultRevisions);
  }


  @DataProvider
  private Object[][] ref_error() {
    return new Object[][] {
      {
        "refs/heads/Master",
        "Failed to fetch ref refs/heads/Master: on case-insensitive file system it clashes with refs/heads/master. Please remove conflicting refs from repository."
      },
      {
        "refs/heads/master/release",
        "Failed to fetch ref refs/heads/master/release: it clashes with refs/heads/master. Please remove conflicting refs from repository."
      }
    };
  }


  @TestFor(issues = "TW-43859")
  @Test(dataProvider = "ref_error")
  public void should_report_conflicting_refs(@NotNull String conflictingRef, @NotNull String expectedError) throws Exception {
    if (TeamCityProperties.getBoolean("teamcity.git.nativeOperationsEnabled")) {
      throw new SkipException("The test is not compatible with native git");
    }
    GitVcsSupport git = git();
    VcsRoot root = vcsRoot().withFetchUrl(myRepo).build();
    //fetch repo
    git.collectChanges(root, "2276eaf76a658f96b5cf3eb25f3e1fda90f6b653", "ad4528ed5c84092fdbe9e0502163cf8d6e6141e7", CheckoutRules.DEFAULT);

    RepositoryStateData state1 = git.getCurrentState(root);

    //create conflicting ref in packed-refs
    File remotePackedRefs = new File(myRepo, "packed-refs");
    FileUtil.writeToFile(remotePackedRefs, ("2276eaf76a658f96b5cf3eb25f3e1fda90f6b653 " + conflictingRef + "\n").getBytes(), true);

    //try to fetch
    RepositoryStateData state2 = git.getCurrentState(root);
    try {
      git.getCollectChangesPolicy().collectChanges(root, state1, state2, CheckoutRules.DEFAULT);
    } catch (VcsException e) {
      //might succeed, but if it fails, then error should explain why
      String msg = e.getMessage();
      then(msg).contains(expectedError);
    }
  }


  @TestFor(issues = "TW-38899")
  @Test(dataProvider = "doFetchInSeparateProcess", dataProviderClass = FetchOptionsDataProvider.class)
  public void ignore_missing_branch(boolean fetchInSeparateProcess) throws Exception {
    myConfig.setSeparateProcessForFetch(fetchInSeparateProcess);
    myConfig.setIgnoreMissingRemoteRef(true);
    myConfig.withFetcherProperties(PluginConfigImpl.IGNORE_MISSING_REMOTE_REF, "true");

    File repo = copyRepository(myTempFiles, dataFile("repo_for_fetch.2.personal"), "repo.git");

    ServerPluginConfig config = myConfig.build();
    VcsRootSshKeyManager manager = new EmptyVcsRootSshKeyManager();
    AtomicBoolean updateRepo = new AtomicBoolean(false);
    //this hook will remove ref in remote repository just before fetch
    GitVcsSupport git = gitSupport().withPluginConfig(myConfig).withBeforeFetchHook(() -> {
      if (updateRepo.get()) {
        FileUtil.delete(repo);
        try {
          copyRepository(dataFile("repo_for_fetch.3"), repo);
        } catch (IOException e) {
          throw new RuntimeException(e);
        }
      }
    }).build();

    VcsRoot root = vcsRoot().withFetchUrl(repo).build();
    RepositoryStateData s0 = createVersionState("refs/heads/master",
                                                map("refs/heads/master", "add81050184d3c818560bdd8839f50024c188586",
                                                    "refs/heads/personal", "add81050184d3c818560bdd8839f50024c188586"));
    RepositoryStateData s1 = createVersionState("refs/heads/master",
                                                map("refs/heads/master", "add81050184d3c818560bdd8839f50024c188586",
                                                    "refs/heads/personal", "d47dda159b27b9a8c4cee4ce98e4435eb5b17168"));
    //init repo on server:
    git.getCollectChangesPolicy().collectChanges(root, s0, s1, CheckoutRules.DEFAULT);

    RepositoryStateData s2 = createVersionState("refs/heads/master",
                                                map("refs/heads/master", "bba7fbcc200b4968e6abd2f7d475dc15306cafc6",
                                                    "refs/heads/personal", "d47dda159b27b9a8c4cee4ce98e4435eb5b17168"));
    //refs/heads/personal ref disappears from remote repo:
    updateRepo.set(true);

    //changes collecting doesn't fail
    git.getCollectChangesPolicy().collectChanges(root, s1, s2, CheckoutRules.DEFAULT);
  }

  @TestFor(issues = "TW-64455")
  public void test_no_second_fetch_if_from_revision_missing() throws Exception {
    final ServerPluginConfig config = myConfig.build();
    final VcsRootSshKeyManager manager = new EmptyVcsRootSshKeyManager();
    final String[] fetchExpected = {"refs/heads/b1;refs/heads/b3;refs/heads/b4;refs/heads/master", "refs/heads/master", "refs/heads/b1;refs/heads/b3;refs/heads/b4"};
    final FetchCommand fetchCommand = new FetchCommandImpl(config, new TransportFactoryImpl(config, manager, myKnownHostsManager), new FetcherProperties(config), manager, myKnownHostsManager) {
      final AtomicInteger fetchHappened = new AtomicInteger(0);
      @Override
      public void fetch(@NotNull Repository db, @NotNull URIish fetchURI, @NotNull FetchSettings settings) throws IOException, VcsException {
        final String refSpecStr = settings.getRefSpecs().stream().map(RefSpec::getSource).sorted(Comparator.naturalOrder()).collect(Collectors.joining(";"));
        if (!fetchExpected[fetchHappened.getAndIncrement()].equals(refSpecStr)) {
          fail("Unexpected fetch happened: " + refSpecStr);
        }
        super.fetch(db, fetchURI, settings);
      }
    };
    final GitVcsSupport git = gitSupport().withPluginConfig(myConfig).withFetchCommand(fetchCommand).build();
    final File repo = getRemoteRepositoryDir("TW-64455-no_second_fetch_if_from_revision_missing_1");
    final VcsRoot root = vcsRoot().withFetchUrl(repo).build();

    //clone repository on server
    final RepositoryStateData versionState = createVersionState("refs/heads/master",
                                                                map("refs/heads/master",
                                                                    "3fe70d1959d56bf478a7ee01f2b5e57bf12e10df",
                                                                    "refs/heads/b1",
                                                                    "7afe31b738eb97b69c9b0ca033548d5a3eabe597",
                                                                    "refs/heads/b3",
                                                                    "27a2e7b1004f3a69fad996f7fd18a14f9a4c4eec",
                                                                    "refs/heads/b4",
                                                                    "65f49c6f9c0970a893ec8e7645a35d8b7d1d7b36"));
    git.getCollectChangesPolicy().collectChanges(root,
                                                 createVersionState("refs/heads/master",
                                                                    map("refs/heads/master",
                                                                        "3fe70d1959d56bf478a7ee01f2b5e57bf12e10df",
                                                                        "refs/heads/b1", null,
                                                                        "refs/heads/b3", null,
                                                                        "refs/heads/b4", null)),
                                                 versionState,
                                                 CheckoutRules.DEFAULT);

    //update remote repository:
    File updatedRepo = getRemoteRepositoryDir("TW-64455-no_second_fetch_if_from_revision_missing_2");
    FileUtil.delete(repo);
    repo.mkdirs();
    FileUtil.copyDir(updatedRepo, repo);

    //delete clone on server
    MirrorManagerImpl mirrors = new MirrorManagerImpl(myConfig.build(), new HashCalculatorImpl(), new RemoteRepositoryUrlInvestigatorImpl());
    File cloneOnServer = mirrors.getMirrorDir(repo.getCanonicalPath());
    FileUtil.delete(cloneOnServer);

    //collect changes in master to clone the repository
    VcsRoot rootMaster = vcsRoot().withFetchUrl(repo).withBranch("master").build();
    git.getCollectChangesPolicy().collectChanges(rootMaster,
                                                   createVersionState("refs/heads/master", "3fe70d1959d56bf478a7ee01f2b5e57bf12e10df"),
                                                   createVersionState("refs/heads/master", "db31739d5d13aef2785189fe4f79b823b5dc6ab6"),
                                                   CheckoutRules.DEFAULT);

    //collect changes
    git.getCollectChangesPolicy().collectChanges(root, versionState,
                                                 createVersionState("refs/heads/master",
                                                                    map("refs/heads/master",
                                                                        "db31739d5d13aef2785189fe4f79b823b5dc6ab6",
                                                                        "refs/heads/b1", "95ff8476374914c77c658f876dd1548b93d88d58",
                                                                        "refs/heads/b3", "6821229bee5b5cf5030e938caa1cb703a0edbc86",
                                                                        "refs/heads/b4", null)),
                                                 CheckoutRules.DEFAULT);
  }

  public void report_per_parent_changed_files() throws Exception {
    // 4 f1=2, f2=2, f3=2
    // |\
    // | 3 f1=1, f2=2, f3=2
    // 2 | f1=2, f2=1, f3=1
    // |/
    // 1 f1=1, f2=1, f3=1

    // setup repo
    File repoDir = myTempFiles.createTempDir();
    Git git = Git.init().setDirectory(repoDir).call();

    File parentDir1 = new File(repoDir, "dir1/dir2/dir3");
    File parentDir2 = new File(repoDir, "dir1/dir2");
    parentDir1.mkdirs();
    parentDir2.mkdirs();

    File f1 = new File(parentDir1, "f1");
    File f2 = new File(parentDir2, "f2");
    File f3 = new File(repoDir, "f3");
    FileUtil.writeFileAndReportErrors(f1, "1");
    FileUtil.writeFileAndReportErrors(f2, "1");
    FileUtil.writeFileAndReportErrors(f3, "1");
    git.add().addFilepattern(".").call();
    RevCommit c1 = git.commit().setAll(true).setMessage("1").call();

    FileUtil.writeFileAndReportErrors(f1, "2");
    RevCommit c2 = git.commit().setAll(true).setMessage("2").call();

    git.branchCreate().setName("branch1").setStartPoint(c1).call();
    git.checkout().setName("branch1").call();
    FileUtil.writeFileAndReportErrors(f2, "2");
    FileUtil.writeFileAndReportErrors(f3, "2");
    RevCommit c3 = git.commit().setAll(true).setMessage("3").call();

    git.checkout().setName("master").call();
    MergeResult result = git.merge().include(c3).setCommit(true).setMessage("4").call();
    String c4 = result.getNewHead().name();

    myConfig.setReportPerParentChangedFiles(true);
    ServerPluginConfig config = myConfig.build();
    GitVcsSupport vcs = gitSupport().withPluginConfig(config).build();

    // collect changes
    VcsRoot root = vcsRoot().withFetchUrl(repoDir).build();

    RepositoryStateData s1 = RepositoryStateData.createVersionState("refs/heads/master", map("refs/heads/master", c1.name()));
    RepositoryStateData s2 = RepositoryStateData.createVersionState("refs/heads/master", map("refs/heads/master", c2.name()));
    RepositoryStateData s3 = RepositoryStateData.createVersionState("refs/heads/master", map("refs/heads/master", c3.name()));
    RepositoryStateData s23 = RepositoryStateData.createVersionState("refs/heads/master", map(
      "refs/heads/master", c2.name(),
      "refs/heads/branch1", c3.name()
    ));
    RepositoryStateData s4 = RepositoryStateData.createVersionState("refs/heads/master", map("refs/heads/master", c4));

    ModificationData m2 = vcs.getCollectChangesPolicy().collectChanges(root, s1, s2, CheckoutRules.DEFAULT).get(0);
    then(getChangedFileAttributes(m2)).isEmpty();

    ModificationData m3 = vcs.getCollectChangesPolicy().collectChanges(root, s1, s3, CheckoutRules.DEFAULT).get(0);
    then(getChangedFileAttributes(m3)).isEmpty();

    ModificationData m4 = vcs.getCollectChangesPolicy().collectChanges(root, s23, s4, CheckoutRules.DEFAULT).get(0);
    then(getChangedFileAttributes(m4)).containsOnly(
      MapEntry.entry("teamcity.transient.changedFiles." + c2.name(), "f3\ndir1/dir2/\n./f2"),
      MapEntry.entry("teamcity.transient.changedFiles." + c3.name(), "dir1/dir2/dir3/\n./f1"));
  }

  public void report_all_files_changed_for_parent_with_unrelated_history() throws Exception {
    UnrelatedHistoryMerge merge = createUnrelatedHistoryMerge();
    myConfig.setReportPerParentChangedFiles(true);
    myConfig.setReportAllFilesChangedForParentsWithoutCommonFiles(true);

    ModificationData m = merge.collectMergeCommit();

    then(getChangedFileAttributes(m)).containsOnly(
      MapEntry.entry("teamcity.transient.changedFiles." + merge.mainline.name(), "projectB/src/\n./b.txt"),
      MapEntry.entry("teamcity.transient.changedFiles." + merge.imported.name(), "**/*"));
  }

  public void report_changed_files_for_parent_with_unrelated_history_when_all_files_changed_marker_disabled() throws Exception {
    UnrelatedHistoryMerge merge = createUnrelatedHistoryMerge();
    myConfig.setReportPerParentChangedFiles(true);
    myConfig.setReportAllFilesChangedForParentsWithoutCommonFiles(false);

    ModificationData m = merge.collectMergeCommit();

    Map<String, String> attributes = getChangedFileAttributes(m);
    then(attributes).containsEntry("teamcity.transient.changedFiles." + merge.mainline.name(), "projectB/src/\n./b.txt");
    then(attributes.get("teamcity.transient.changedFiles." + merge.imported.name()))
      .isNotEqualTo("**/*")
      .contains("projectA/\n./a.txt")
      .contains("projectB/src/\n./b.txt");
  }

  /**
   * <pre>
   * 3       merge, files: projectA/a.txt, projectB/src/b.txt
   * |\
   * 1 2     1 - mainline, files: projectA/a.txt; 2 - unrelated history, files: src/b.txt
   * </pre>
   */
  @NotNull
  private UnrelatedHistoryMerge createUnrelatedHistoryMerge() throws Exception {
    File repoDir = myTempFiles.createTempDir();
    Git git = Git.init().setDirectory(repoDir).call();

    writeFile(new File(repoDir, "projectA/a.txt"), "a");
    git.add().addFilepattern(".").call();
    RevCommit mainline = git.commit().setMessage("1").call();

    git.checkout().setOrphan(true).setName("imported").call();
    git.rm().addFilepattern("projectA/a.txt").call();
    writeFile(new File(repoDir, "src/b.txt"), "b");
    git.add().addFilepattern("src").call();
    RevCommit imported = git.commit().setMessage("2").call();

    // a merge of the unrelated history under the projectB prefix, like a subtree merge into a monorepo
    git.checkout().setName("master").call();
    FileUtil.delete(new File(repoDir, "src"));
    writeFile(new File(repoDir, "projectB/src/b.txt"), "b");
    git.add().addFilepattern("projectB").call();
    git.getRepository().writeMergeHeads(Collections.singletonList(imported));
    RevCommit merge = git.commit().setMessage("3").call();
    then(merge.getParents()).extracting(RevCommit::name).containsExactly(mainline.name(), imported.name());

    return new UnrelatedHistoryMerge(repoDir, mainline, imported, merge);
  }

  private static void writeFile(@NotNull File file, @NotNull String content) throws IOException {
    file.getParentFile().mkdirs();
    FileUtil.writeFileAndReportErrors(file, content);
  }

  private final class UnrelatedHistoryMerge {
    private final File repoDir;
    private final RevCommit mainline;
    private final RevCommit imported;
    private final RevCommit merge;

    private UnrelatedHistoryMerge(@NotNull File repoDir, @NotNull RevCommit mainline, @NotNull RevCommit imported, @NotNull RevCommit merge) {
      this.repoDir = repoDir;
      this.mainline = mainline;
      this.imported = imported;
      this.merge = merge;
    }

    @NotNull
    private ModificationData collectMergeCommit() throws VcsException, IOException {
      GitVcsSupport vcs = gitSupport().withPluginConfig(myConfig.build()).build();
      VcsRoot root = vcsRoot().withFetchUrl(repoDir).build();
      RepositoryStateData from = createVersionState("refs/heads/master", map("refs/heads/master", mainline.name(),
                                                                             "refs/heads/imported", imported.name()));
      RepositoryStateData to = createVersionState("refs/heads/master", map("refs/heads/master", merge.name(),
                                                                           "refs/heads/imported", imported.name()));
      List<ModificationData> changes = vcs.getCollectChangesPolicy().collectChanges(root, from, to, CheckoutRules.DEFAULT);
      then(changes).extracting(ModificationData::getVersion).containsExactly(merge.name());
      return changes.get(0);
    }
  }

  private Map<String, String> getChangedFileAttributes(@NotNull ModificationData m) {
    return m.getAttributes().entrySet().stream().filter(e -> e.getKey().startsWith("teamcity.transient.changedFiles.")).collect(Collectors.toMap(e -> e.getKey(), e -> e .getValue()));
  }

  @TestFor(issues = "TW-59696")
  @Test(enabled = false)
  public void report_per_parent_changed_files_during_merge_file_content_taken_from_one_of_parents() throws Exception {
    // setup repo
    File repoDir = myTempFiles.createTempDir();
    Git git = Git.init().setDirectory(repoDir).call();

    File parentDir1 = new File(repoDir, "dir1");
    parentDir1.mkdirs();

    File f1 = new File(parentDir1, "f1");
    FileUtil.writeFileAndReportErrors(f1, "1");
    git.add().addFilepattern(".").call();
    RevCommit c1 = git.commit().setAll(true).setMessage("1").call();

    git.branchCreate().setName("branch1").setStartPoint(c1).call();
    git.checkout().setName("branch1").call();
    FileUtil.writeFileAndReportErrors(f1, "2");
    RevCommit c2 = git.commit().setAll(true).setMessage("2").call();

    git.checkout().setName("master").call();
    FileUtil.writeFileAndReportErrors(f1, "2 ");
    RevCommit c3 = git.commit().setAll(true).setMessage("3").call();

    MergeResult result = git.merge().include(c2).setStrategy(MergeStrategy.OURS).setCommit(true).setMessage("4").call();
    String c4 = result.getNewHead().name();

    myConfig.setReportPerParentChangedFiles(true);
    ServerPluginConfig config = myConfig.build();
    GitVcsSupport vcs = gitSupport().withPluginConfig(config).build();

    // collect changes
    VcsRoot root = vcsRoot().withFetchUrl(repoDir).build();

    RepositoryStateData s1 = RepositoryStateData.createVersionState("refs/heads/master", map("refs/heads/master", c3.name()));
    RepositoryStateData s2 = RepositoryStateData.createVersionState("refs/heads/master", map("refs/heads/master", c4));

    ModificationData merge = vcs.getCollectChangesPolicy().collectChanges(root, s1, s2, CheckoutRules.DEFAULT).get(0);
    then(merge.getAttributes()).isNotEmpty();

    then(merge.getAttributes()).containsOnly(
      MapEntry.entry("teamcity.transient.changedFiles." + c2.name(), "dir1/\n./f1"),
      MapEntry.entry("teamcity.transient.changedFiles." + c3.name(), "dir1/\n./f1"));
  }

  @Test
  @TestFor(issues = "TW-71924")
  public void fetch_remote_refs_factor() throws Exception {
    setInternalProperty("teamcity.git.nativeOperationsEnabled", "true");
    myConfig.setFetchRemoteBranchesFactor(0.01f);

    ServerPluginConfig config = myConfig.build();
    GitVcsSupport vcs = gitSupport().withPluginConfig(config).build();

    File repo = copyRepository(myTempFiles, dataFile("repo.git"), "repo.git");
    VcsRoot root = vcsRoot().withFetchUrl(repo).build();

    final RepositoryStateData from = createVersionState("refs/heads/master",
                                                        map("refs/heads/master", "5711cbfe566b6c92e331f95d4b236483f4532eed",
                                                            "refs/heads/TW-66105", "465ad9f630e451b9f2b782ffb09804c6a98c4bb9"));
    final RepositoryStateData to = createVersionState("refs/heads/master",
                                                      map("refs/heads/master", "465ad9f630e451b9f2b782ffb09804c6a98c4bb9",
                                                          "refs/heads/TW-66105", "7574b5358ac09d61ec5cb792d4462230de1d00c2"));
    vcs.getCollectChangesPolicy().collectChanges(root, from, to, CheckoutRules.DEFAULT).get(0);

    final RepositoryManager repositoryManager = vcs.getRepositoryManager();
    final String fetchUrl = repo.getCanonicalPath();

    assertNotNull(vcs.getCommitLoader().findCommit(repositoryManager.openRepository(new URIish(fetchUrl)), "b96aa6a603a178bcf34ac0aff54c004104381f41"));
  }

  @Test
  @TestFor(issues = "TW-71924")
  public void fetch_remote_refs_factor_ignored_if_single_branch_in_state() throws Exception {
    myConfig.setFetchRemoteBranchesFactor(0.01f);

    ServerPluginConfig config = myConfig.build();
    GitVcsSupport vcs = gitSupport().withPluginConfig(config).build();

    File repo = copyRepository(myTempFiles, dataFile("repo.git"), "repo.git");
    VcsRoot root = vcsRoot().withFetchUrl(repo).build();

    final RepositoryStateData from = createVersionState("refs/heads/master",
                                                        map("refs/heads/master", "5711cbfe566b6c92e331f95d4b236483f4532eed"));
    final RepositoryStateData to = createVersionState("refs/heads/master",
                                                      map("refs/heads/master", "465ad9f630e451b9f2b782ffb09804c6a98c4bb9"));
    vcs.getCollectChangesPolicy().collectChanges(root, from, to, CheckoutRules.DEFAULT).get(0);

    final RepositoryManager repositoryManager = vcs.getRepositoryManager();
    final String fetchUrl = repo.getCanonicalPath();

    assertNull(vcs.getCommitLoader().findCommit(repositoryManager.openRepository(new URIish(fetchUrl)), "b96aa6a603a178bcf34ac0aff54c004104381f41"));
  }

  public void older_state_of_branch_already_fetched_past_it_is_not_fetched_again() throws Exception {
    File repoDir = myTempFiles.createTempDir();
    List<RevCommit> commits = createLinearHistory(repoDir, 4);
    GitVcsSupport vcs = git();
    VcsRoot root = vcsRoot().withFetchUrl(repoDir).build();

    vcs.getCollectChangesPolicy().collectChanges(root, masterState(commits.get(0)), masterState(commits.get(3)), CheckoutRules.DEFAULT);
    // any fetch fails from now on
    FileUtil.delete(repoDir);

    List<ModificationData> changes = vcs.getCollectChangesPolicy().collectChanges(root, masterState(commits.get(0)), masterState(commits.get(1)), CheckoutRules.DEFAULT);

    then(changes).extracting(ModificationData::getVersion).containsExactly(commits.get(1).name());
    then(localMasterRevision(vcs, repoDir)).isEqualTo(commits.get(3).name());
  }

  public void force_pushed_tip_fails_collecting_changes_up_to_the_state_without_fetching_all_refs() throws Exception {
    myConfig.setFailFastOnMovedTips(true); // its default depends on the version of the TeamCity artifacts on the classpath
    ForcePushedBranch branch = forcePushedBranch();

    Throwable error = catchThrowable(() -> branch.vcs.getCollectChangesPolicy()
                                                     .collectChangesExtended(branch.root, masterState(branch.fetched), branch.root, masterState(branch.forcePushedAway), CheckoutRules.DEFAULT));

    then(error).isInstanceOf(VcsException.class).hasMessageContaining("Revisions missing in the local repository");
    then(((VcsException)error).isRecoverable()).isTrue();
    then(branch.fetches.getFetchCount()).as("the selective fetch only, TeamCity takes a new state after the error").isEqualTo(1);
  }

  public void force_pushed_tip_requested_by_revision_is_searched_in_all_refs() throws Exception {
    myConfig.setFailFastOnMovedTips(true); // its default depends on the version of the TeamCity artifacts on the classpath
    ForcePushedBranch branch = forcePushedBranch();

    // e.g. the revision based API passes the requested revision as a tip, and no new state can replace it
    Throwable error = catchThrowable(() -> branch.vcs.getCollectChangesPolicy()
                                                     .collectChanges(branch.root, masterState(branch.fetched), masterState(branch.forcePushedAway), CheckoutRules.DEFAULT));

    then(error).isInstanceOf(VcsException.class);
    then(branch.fetches.getFetchCount()).as("the selective fetch and the fetch of all refs").isEqualTo(2);
  }

  public void force_pushed_tip_is_searched_in_all_refs_when_failing_fast_is_disabled() throws Exception {
    myConfig.setFailFastOnMovedTips(false);
    ForcePushedBranch branch = forcePushedBranch();

    Throwable error = catchThrowable(() -> branch.vcs.getCollectChangesPolicy()
                                                     .collectChangesExtended(branch.root, masterState(branch.fetched), branch.root, masterState(branch.forcePushedAway), CheckoutRules.DEFAULT));

    then(error).isInstanceOf(VcsException.class);
    then(branch.fetches.getFetchCount()).as("the selective fetch and the fetch of all refs").isEqualTo(2);
  }

  public void force_pushed_tip_is_searched_in_all_refs_when_missing_tips_are_not_recoverable() throws Exception {
    myConfig.setFailFastOnMovedTips(true); // its default depends on the version of the TeamCity artifacts on the classpath
    setInternalProperty("teamcity.git.treatMissingCommitAsRecoverableError", "false");
    ForcePushedBranch branch = forcePushedBranch();

    // nothing repeats the operation after the error, so there is no new state to wait for
    Throwable error = catchThrowable(() -> branch.vcs.getCollectChangesPolicy()
                                                     .collectChangesExtended(branch.root, masterState(branch.fetched), branch.root, masterState(branch.forcePushedAway), CheckoutRules.DEFAULT));

    then(error).isInstanceOf(VcsException.class);
    then(((VcsException)error).isRecoverable()).isFalse();
    then(branch.fetches.getFetchCount()).as("the selective fetch and the fetch of all refs").isEqualTo(2);
  }

  public void tip_of_branch_moved_forward_is_fetched_selectively() throws Exception {
    myConfig.setFailFastOnMovedTips(true); // its default depends on the version of the TeamCity artifacts on the classpath
    File repoDir = myTempFiles.createTempDir();
    List<RevCommit> commits = createLinearHistory(repoDir, 2);
    GitSupportBuilder builder = gitSupport().withPluginConfig(myConfig.setFetchAllRefsEnabled(true));
    FetchCommandCountDecorator fetches = new FetchCommandCountDecorator(builder.getDefaultFetchCommand());
    GitVcsSupport vcs = builder.withFetchCommand(fetches).build();
    mySupports.add(vcs);
    VcsRoot root = vcsRoot().withFetchUrl(repoDir).build();
    vcs.getCollectChangesPolicy().collectChanges(root, masterState(commits.get(0)), masterState(commits.get(1)), CheckoutRules.DEFAULT);
    RevCommit inState = commit(repoDir, "in state");
    commit(repoDir, "pushed after the state was taken"); // the branch moves forward, the state's tip is still in it
    fetches.resetFetchCounter();

    ChangesCollectionResult result = vcs.getCollectChangesPolicy().collectChangesExtended(root, masterState(commits.get(1)), root, masterState(inState), CheckoutRules.DEFAULT);

    then(result.getCollectChangesResult()).extracting(ModificationData::getVersion).containsExactly(inState.name());
    then(fetches.getFetchCount()).isEqualTo(1);
  }

  public void tip_still_in_its_remote_ref_is_searched_in_all_refs_when_the_selective_fetch_missed_it() throws Exception {
    myConfig.setFailFastOnMovedTips(true); // its default depends on the version of the TeamCity artifacts on the classpath
    File repoDir = myTempFiles.createTempDir();
    List<RevCommit> commits = createLinearHistory(repoDir, 2);
    GitSupportBuilder builder = gitSupport().withPluginConfig(myConfig.setFetchAllRefsEnabled(true));
    FetchCommand defaultFetchCommand = builder.getDefaultFetchCommand();
    AtomicBoolean skipNextFetch = new AtomicBoolean();
    FetchCommandCountDecorator fetches = new FetchCommandCountDecorator((db, fetchURI, settings) -> {
      if (!skipNextFetch.getAndSet(false)) defaultFetchCommand.fetch(db, fetchURI, settings);
    });
    GitVcsSupport vcs = builder.withFetchCommand(fetches).build();
    mySupports.add(vcs);
    VcsRoot root = vcsRoot().withFetchUrl(repoDir).build();
    vcs.getCollectChangesPolicy().collectChanges(root, masterState(commits.get(0)), masterState(commits.get(1)), CheckoutRules.DEFAULT);
    RevCommit tip = commit(repoDir, "tip");
    // the selective fetch brings nothing, e.g. it could not update the local ref because of a conflict with another one, while the remote ref still points to the tip
    skipNextFetch.set(true);
    fetches.resetFetchCounter();

    ChangesCollectionResult result = vcs.getCollectChangesPolicy().collectChangesExtended(root, masterState(commits.get(1)), root, masterState(tip), CheckoutRules.DEFAULT);

    then(result.getCollectChangesResult()).extracting(ModificationData::getVersion).containsExactly(tip.name());
    then(fetches.getFetchCount()).as("the selective fetch and the fetch of all refs").isEqualTo(2);
  }

  /**
   * The local clone has fetched the master branch up to {@link ForcePushedBranch#fetched}, then {@link ForcePushedBranch#forcePushedAway} was pushed to it
   * and replaced by another commit with the same parent, as a force push does; the remote repository does not send the commit which is not in any ref
   */
  @NotNull
  private ForcePushedBranch forcePushedBranch() throws Exception {
    File repoDir = myTempFiles.createTempDir();
    List<RevCommit> commits = createLinearHistory(repoDir, 2);
    GitSupportBuilder builder = gitSupport().withPluginConfig(myConfig.setFetchAllRefsEnabled(true));
    FetchCommandCountDecorator fetches = new FetchCommandCountDecorator(builder.getDefaultFetchCommand());
    GitVcsSupport vcs = builder.withFetchCommand(fetches).build();
    mySupports.add(vcs);
    VcsRoot root = vcsRoot().withFetchUrl(repoDir).build();
    vcs.getCollectChangesPolicy().collectChanges(root, masterState(commits.get(0)), masterState(commits.get(1)), CheckoutRules.DEFAULT);

    RevCommit forcePushedAway = commit(repoDir, "force pushed away");
    try (Git git = Git.open(repoDir)) {
      git.reset().setMode(ResetCommand.ResetType.HARD).setRef(commits.get(1).name()).call();
    }
    commit(repoDir, "replacement");
    fetches.resetFetchCounter();
    return new ForcePushedBranch(vcs, root, fetches, commits.get(1), forcePushedAway);
  }

  @NotNull
  private static RevCommit commit(@NotNull File repoDir, @NotNull String message) throws Exception {
    try (Git git = Git.open(repoDir)) {
      FileUtil.writeFileAndReportErrors(new File(repoDir, "file.txt"), message);
      git.add().addFilepattern(".").call();
      return git.commit().setMessage(message).call();
    }
  }

  private static final class ForcePushedBranch {
    private final GitVcsSupport vcs;
    private final VcsRoot root;
    private final FetchCommandCountDecorator fetches;
    private final RevCommit fetched;
    private final RevCommit forcePushedAway;

    private ForcePushedBranch(@NotNull GitVcsSupport vcs, @NotNull VcsRoot root, @NotNull FetchCommandCountDecorator fetches,
                              @NotNull RevCommit fetched, @NotNull RevCommit forcePushedAway) {
      this.vcs = vcs;
      this.root = root;
      this.fetches = fetches;
      this.fetched = fetched;
      this.forcePushedAway = forcePushedAway;
    }
  }

  public void tip_of_deleted_branch_missed_by_fetch_of_all_refs_is_not_fetched_again_for_any_root_of_the_clone() throws Exception {
    myConfig.setFetchAllRefsEnabled(true);
    DeletedBranch branch = deletedBranch();

    Throwable firstError = catchThrowable(() -> branch.vcs.getCollectChangesPolicy()
                                                          .collectChangesExtended(branch.root, branch.fromState(), branch.root, branch.toState(), CheckoutRules.DEFAULT));
    then(firstError).isInstanceOf(VcsException.class).hasMessageContaining("Revisions missing in the local repository");
    then(branch.fetches.getFetchCount()).as("the fetch of all refs, the deleted branch has nothing to fetch selectively").isEqualTo(1);

    Throwable secondError = catchThrowable(() -> branch.vcs.getCollectChangesPolicy()
                                                           .collectChangesExtended(branch.root, branch.fromState(), branch.root, branch.toState(), CheckoutRules.DEFAULT));
    then(secondError).isInstanceOf(VcsException.class).hasMessageContaining("Revisions missing in the local repository");
    then(((VcsException)secondError).isRecoverable()).isTrue();
    then(branch.fetches.getFetchCount()).as("no fetch of all refs again").isEqualTo(1);

    // another VCS root of the same repository shares the clone
    VcsRoot anotherRoot = vcsRoot().withFetchUrl(branch.repoDir).withBranch("refs/heads/feature-of-another-root").build();
    Throwable anotherRootError = catchThrowable(() -> branch.vcs.getCollectChangesPolicy()
                                                                .collectChangesExtended(anotherRoot, branch.fromState(), anotherRoot, branch.toState(), CheckoutRules.DEFAULT));
    then(anotherRootError).isInstanceOf(VcsException.class).hasMessageContaining("Revisions missing in the local repository");
    then(branch.fetches.getFetchCount()).as("no fetch of all refs for another VCS root of the clone either").isEqualTo(1);
  }

  public void tip_missed_by_fetch_of_all_refs_is_fetched_again_for_a_caller_which_does_not_fail_fast() throws Exception {
    myConfig.setFetchAllRefsEnabled(true);
    DeletedBranch branch = deletedBranch();
    catchThrowable(() -> branch.vcs.getCollectChangesPolicy()
                                   .collectChangesExtended(branch.root, branch.fromState(), branch.root, branch.toState(), CheckoutRules.DEFAULT));
    then(branch.fetches.getFetchCount()).isEqualTo(1);

    // the commit can be pushed to a ref outside of the state meanwhile, and nothing repeats an operation which cannot take a new state
    Throwable fixedStateError = catchThrowable(() -> branch.vcs.getCollectChangesPolicy()
                                                               .collectChanges(branch.root, branch.fromState(), branch.toState(), CheckoutRules.DEFAULT));
    then(fixedStateError).isInstanceOf(VcsException.class).hasMessageContaining("Revisions missing in the local repository");
    then(branch.fetches.getFetchCount()).as("the fetch of all refs for a caller passing a fixed state").isEqualTo(2);

    setInternalProperty("teamcity.git.treatMissingCommitAsRecoverableError", "false");
    catchThrowable(() -> branch.vcs.getCollectChangesPolicy()
                                   .collectChangesExtended(branch.root, branch.fromState(), branch.root, branch.toState(), CheckoutRules.DEFAULT));
    then(branch.fetches.getFetchCount()).as("the fetch of all refs when the error is not recoverable").isEqualTo(3);

    setInternalProperty("teamcity.git.treatMissingCommitAsRecoverableError", "true");
    myConfig.setFailFastOnMovedTips(false);
    catchThrowable(() -> branch.vcs.getCollectChangesPolicy()
                                   .collectChangesExtended(branch.root, branch.fromState(), branch.root, branch.toState(), CheckoutRules.DEFAULT));
    then(branch.fetches.getFetchCount()).as("the fetch of all refs when failing fast is disabled").isEqualTo(4);
  }

  public void tip_missed_by_fetch_of_all_refs_is_fetched_once_its_ref_points_to_it_again() throws Exception {
    myConfig.setFetchAllRefsEnabled(true);
    DeletedBranch branch = deletedBranch();
    catchThrowable(() -> branch.vcs.getCollectChangesPolicy()
                                   .collectChangesExtended(branch.root, branch.fromState(), branch.root, branch.toState(), CheckoutRules.DEFAULT));
    try (Git git = Git.open(branch.repoDir)) {
      git.branchCreate().setName("feature").setStartPoint(branch.gone).call(); // the commit is pushed to the branch again
    }
    branch.fetches.resetFetchCounter();

    ChangesCollectionResult result = branch.vcs.getCollectChangesPolicy()
                                               .collectChangesExtended(branch.root, branch.fromState(), branch.root, branch.toState(), CheckoutRules.DEFAULT);

    then(result.getCollectChangesResult()).extracting(ModificationData::getVersion).containsExactly(branch.gone.name());
    then(branch.fetches.getFetchCount()).as("the selective fetch").isEqualTo(1);
  }

  public void tip_missed_by_fetch_of_all_refs_is_searched_in_all_refs_when_its_ref_points_to_it_again_but_the_selective_fetch_misses_it() throws Exception {
    myConfig.setFetchAllRefsEnabled(true);
    DeletedBranch branch = deletedBranch();
    catchThrowable(() -> branch.vcs.getCollectChangesPolicy()
                                   .collectChangesExtended(branch.root, branch.fromState(), branch.root, branch.toState(), CheckoutRules.DEFAULT));
    then(branch.fetches.getFetchCount()).isEqualTo(1);
    try (Git git = Git.open(branch.repoDir)) {
      git.branchCreate().setName("feature").setStartPoint(branch.gone).call(); // the commit is pushed to the branch again
    }
    branch.selectiveFetchesBringNothing.set(true);
    branch.fetches.resetFetchCounter();

    // the remote ref points to the commit, so the remembered miss is out of date: the next state would have the same commit, and failing would not end
    ChangesCollectionResult result = branch.vcs.getCollectChangesPolicy()
                                               .collectChangesExtended(branch.root, branch.fromState(), branch.root, branch.toState(), CheckoutRules.DEFAULT);

    then(result.getCollectChangesResult()).extracting(ModificationData::getVersion).containsExactly(branch.gone.name());
    then(branch.fetches.getFetchCount()).as("the selective fetch, which brought nothing, and the fetch of all refs").isEqualTo(2);
  }

  public void tag_missed_by_fetch_of_all_refs_is_searched_in_all_refs_when_it_points_to_it_again_but_the_selective_fetch_misses_it() throws Exception {
    myConfig.setFetchAllRefsEnabled(true);
    DeletedBranch branch = deletedBranch();
    VcsRoot root = vcsRoot().withFetchUrl(branch.repoDir).withReportTags(true).build();
    // the state was taken before the tag was deleted; a state has the commit of an annotated tag, not the tag object
    RepositoryStateData toState = createVersionState("refs/heads/master", map("refs/heads/master", branch.master.name(), "refs/tags/v1", branch.gone.name()));
    catchThrowable(() -> branch.vcs.getCollectChangesPolicy().collectChangesExtended(root, branch.fromState(), root, toState, CheckoutRules.DEFAULT));
    then(branch.fetches.getFetchCount()).isEqualTo(1);
    try (Git git = Git.open(branch.repoDir)) {
      git.tag().setName("v1").setObjectId(branch.gone).setAnnotated(true).setMessage("v1").call(); // the tag is pushed again
    }
    branch.selectiveFetchesBringNothing.set(true);
    branch.fetches.resetFetchCounter();

    ChangesCollectionResult result = branch.vcs.getCollectChangesPolicy().collectChangesExtended(root, branch.fromState(), root, toState, CheckoutRules.DEFAULT);

    then(result.getCollectChangesResult()).extracting(ModificationData::getVersion).containsExactly(branch.gone.name());
    then(branch.fetches.getFetchCount()).as("the selective fetch, which brought nothing, and the fetch of all refs").isEqualTo(2);
  }

  public void tip_missed_by_fetch_of_all_refs_is_not_fetched_again_when_updating_the_local_clone() throws Exception {
    myConfig.setFetchAllRefsEnabled(true);
    DeletedBranch branch = deletedBranch();
    GitClonesUpdater updater = new GitClonesUpdater(EventDispatcher.create(RepositoryStateListener.class), EventDispatcher.create(BuildServerListener.class),
                                                    Mockito.mock(ServerResponsibility.class), branch.vcs, branch.vcs.getRepositoryManager());

    // another node took the state before the branch was deleted, and this node updates its clone to it
    updater.updateLocalClone(branch.root, branch.toState());
    then(branch.fetches.getFetchCount()).as("the fetch of all refs, the deleted branch has nothing to fetch selectively").isEqualTo(1);

    updater.updateLocalClone(branch.root, branch.toState());
    then(branch.fetches.getFetchCount()).as("no fetch of all refs again for the remembered miss").isEqualTo(1);
  }

  public void local_clone_update_does_not_wait_for_the_write_lock_of_the_clone() throws Exception {
    DeletedBranch branch = deletedBranch();
    RevCommit newCommit = commitToMaster(branch);
    GitClonesUpdater updater = clonesUpdater(branch);
    CountDownLatch release = new CountDownLatch(1);
    Thread holder = holdWriteLock(branch, release, TimeUnit.MINUTES.toMillis(1)); // another operation fetches into the clone meanwhile
    try {
      CompletableFuture.runAsync(() -> updater.updateLocalClone(branch.root, masterState(newCommit))).get(10, TimeUnit.SECONDS);
      then(branch.fetches.getFetchCount()).as("no fetch while another operation holds the write lock").isZero();
    } finally {
      release.countDown();
      holder.join();
    }

    updater.updateLocalClone(branch.root, masterState(newCommit));
    then(branch.fetches.getFetchCount()).as("the fetch once the write lock is free").isEqualTo(1);
  }

  public void local_clone_update_waits_for_the_write_lock_as_long_as_configured_when_it_updates() throws Exception {
    DeletedBranch branch = deletedBranch();
    RevCommit newCommit = commitToMaster(branch);
    GitClonesUpdater updater = clonesUpdater(branch);
    // the timeout is read for every update, so a change of the internal property applies to the updater which is already running
    setInternalProperty(PluginConfigImpl.LOCAL_CLONE_UPDATE_WRITE_LOCK_TIMEOUT + ".seconds", "10");
    // another operation holds the write lock for a second, much longer than the default timeout of the update
    Thread holder = holdWriteLock(branch, new CountDownLatch(1), TimeUnit.SECONDS.toMillis(1));
    try {
      CompletableFuture.runAsync(() -> updater.updateLocalClone(branch.root, masterState(newCommit))).get(10, TimeUnit.SECONDS);
    } finally {
      holder.join();
    }

    then(branch.fetches.getFetchCount()).as("the fetch once the other operation released the write lock").isEqualTo(1);
  }

  @NotNull
  private static RevCommit commitToMaster(@NotNull DeletedBranch branch) throws Exception {
    try (Git git = Git.open(branch.repoDir)) {
      FileUtil.writeFileAndReportErrors(new File(branch.repoDir, "new.txt"), "new");
      git.add().addFilepattern(".").call();
      return git.commit().setMessage("new").call();
    }
  }

  @NotNull
  private static GitClonesUpdater clonesUpdater(@NotNull DeletedBranch branch) {
    return new GitClonesUpdater(EventDispatcher.create(RepositoryStateListener.class), EventDispatcher.create(BuildServerListener.class),
                                Mockito.mock(ServerResponsibility.class), branch.vcs, branch.vcs.getRepositoryManager());
  }

  @NotNull
  private static ReentrantLock writeLockOf(@NotNull DeletedBranch branch) throws Exception {
    OperationContext context = branch.vcs.createContext(branch.root, "test");
    try {
      return branch.vcs.getRepositoryManager().getWriteLock(context.getRepository().getDirectory());
    } finally {
      context.close();
    }
  }

  /**
   * @return a started thread which holds the write lock of the clone until the latch is released, but not longer than the specified time
   */
  @NotNull
  private static Thread holdWriteLock(@NotNull DeletedBranch branch, @NotNull CountDownLatch release, long holdMillis) throws Exception {
    ReentrantLock writeLock = writeLockOf(branch);
    CountDownLatch locked = new CountDownLatch(1);
    Thread holder = new Thread(() -> {
      writeLock.lock();
      try {
        locked.countDown();
        release.await(holdMillis, TimeUnit.MILLISECONDS);
      } catch (InterruptedException ignored) {
      } finally {
        writeLock.unlock();
      }
    });
    holder.start();
    then(locked.await(10, TimeUnit.SECONDS)).as("the other operation holds the write lock").isTrue();
    return holder;
  }

  public void tip_missed_by_fetch_of_all_refs_without_tags_is_fetched_again_with_tags() throws Exception {
    myConfig.setFetchAllRefsEnabled(false); // a root which does not report tags then fetches all refs without the tags
    DeletedBranch branch = deletedBranch();
    catchThrowable(() -> branch.vcs.getCollectChangesPolicy()
                                   .collectChangesExtended(branch.root, branch.fromState(), branch.root, branch.toState(), CheckoutRules.DEFAULT));
    then(branch.fetches.getFetchCount()).isEqualTo(1);

    // a tag could contain the commit, the fetch without tags did not look there
    VcsRoot reportingTags = vcsRoot().withFetchUrl(branch.repoDir).withReportTags(true).build();
    catchThrowable(() -> branch.vcs.getCollectChangesPolicy()
                                   .collectChangesExtended(reportingTags, branch.fromState(), reportingTags, branch.toState(), CheckoutRules.DEFAULT));

    then(branch.fetches.getFetchCount()).as("the fetch of all refs with the tags").isEqualTo(2);
  }

  public void tip_missed_by_fetch_of_all_refs_is_fetched_again_when_missing_tips_are_not_remembered() throws Exception {
    myConfig.setFetchAllRefsEnabled(true);
    setInternalProperty(PluginConfigImpl.MISSING_TIPS_CACHE_TTL, "0");
    DeletedBranch branch = deletedBranch();

    for (int i = 0; i < 2; i++) {
      catchThrowable(() -> branch.vcs.getCollectChangesPolicy()
                                     .collectChangesExtended(branch.root, branch.fromState(), branch.root, branch.toState(), CheckoutRules.DEFAULT));
    }

    then(branch.fetches.getFetchCount()).as("a fetch of all refs for every call").isEqualTo(2);
  }

  public void tip_missed_by_fetch_of_all_refs_is_fetched_again_after_its_time_to_live() throws Exception {
    myConfig.setFetchAllRefsEnabled(true);
    setInternalProperty(PluginConfigImpl.MISSING_TIPS_CACHE_TTL, "200");
    DeletedBranch branch = deletedBranch();
    catchThrowable(() -> branch.vcs.getCollectChangesPolicy()
                                   .collectChangesExtended(branch.root, branch.fromState(), branch.root, branch.toState(), CheckoutRules.DEFAULT));

    WaitForAssertions.doWaitForAssert(() -> {
      branch.fetches.resetFetchCounter();
      catchThrowable(() -> branch.vcs.getCollectChangesPolicy()
                                     .collectChangesExtended(branch.root, branch.fromState(), branch.root, branch.toState(), CheckoutRules.DEFAULT));
      then(branch.fetches.getFetchCount()).as("a fetch of all refs once the remembered miss has expired").isEqualTo(1);
    });
  }

  /**
   * Creates a repository, collects changes in its default branch, and then creates a branch and deletes it, as if it was deleted after a state with it was taken:
   * the commit of the branch is in no ref, so neither the selective fetch, which has nothing to fetch for the deleted branch, nor the fetch of all refs finds it
   */
  @NotNull
  private DeletedBranch deletedBranch() throws Exception {
    myConfig.setFailFastOnMovedTips(true); // its default depends on the version of the TeamCity artifacts on the classpath
    File repoDir = myTempFiles.createTempDir();
    List<RevCommit> commits = createLinearHistory(repoDir, 2);
    GitSupportBuilder builder = gitSupport().withPluginConfig(myConfig);
    FetchCommand defaultFetchCommand = builder.getDefaultFetchCommand();
    AtomicBoolean selectiveFetchesBringNothing = new AtomicBoolean();
    FetchCommandCountDecorator fetches = new FetchCommandCountDecorator((db, fetchURI, settings) -> {
      if (selectiveFetchesBringNothing.get() && settings.getFetchMode() == FetchSettings.FetchMode.FETCH_REF_SPECS) return;
      defaultFetchCommand.fetch(db, fetchURI, settings);
    });
    GitVcsSupport vcs = builder.withFetchCommand(fetches).build();
    mySupports.add(vcs);
    VcsRoot root = vcsRoot().withFetchUrl(repoDir).build();
    vcs.getCollectChangesPolicy().collectChanges(root, masterState(commits.get(0)), masterState(commits.get(1)), CheckoutRules.DEFAULT);

    RevCommit gone;
    try (Git git = Git.open(repoDir)) {
      git.checkout().setCreateBranch(true).setName("feature").call();
      FileUtil.writeFileAndReportErrors(new File(repoDir, "feature.txt"), "feature");
      git.add().addFilepattern(".").call();
      gone = git.commit().setMessage("feature").call();
      git.checkout().setName("master").call();
      git.branchDelete().setBranchNames("feature").setForce(true).call();
    }
    fetches.resetFetchCounter();
    return new DeletedBranch(repoDir, vcs, root, fetches, selectiveFetchesBringNothing, commits.get(1), gone);
  }

  private static final class DeletedBranch {
    private final File repoDir;
    private final GitVcsSupport vcs;
    private final VcsRoot root;
    private final FetchCommandCountDecorator fetches;
    /** when set, the selective fetches are counted but fetch nothing, e.g. as if they could not update the local refs */
    private final AtomicBoolean selectiveFetchesBringNothing;
    private final RevCommit master;
    private final RevCommit gone;

    private DeletedBranch(@NotNull File repoDir, @NotNull GitVcsSupport vcs, @NotNull VcsRoot root, @NotNull FetchCommandCountDecorator fetches,
                          @NotNull AtomicBoolean selectiveFetchesBringNothing, @NotNull RevCommit master, @NotNull RevCommit gone) {
      this.repoDir = repoDir;
      this.vcs = vcs;
      this.root = root;
      this.fetches = fetches;
      this.selectiveFetchesBringNothing = selectiveFetchesBringNothing;
      this.master = master;
      this.gone = gone;
    }

    @NotNull
    RepositoryStateData fromState() {
      return masterState(master);
    }

    /**
     * @return the state taken before the branch was deleted
     */
    @NotNull
    RepositoryStateData toState() {
      return masterAndFeatureState(master, gone);
    }
  }

  public void fetch_command_reports_fetch_of_all_refs_after_revision_not_found_by_selective_fetch() throws Exception {
    File repoDir = myTempFiles.createTempDir();
    List<RevCommit> commits = createLinearHistory(repoDir, 2);
    RevCommit otherBranchCommit;
    try (Git git = Git.open(repoDir)) {
      git.checkout().setCreateBranch(true).setName("other").setStartPoint(commits.get(0)).call();
      FileUtil.writeFileAndReportErrors(new File(repoDir, "file.txt"), "other");
      git.add().addFilepattern(".").call();
      otherBranchCommit = git.commit().setMessage("other").call();
    }
    GitSupportBuilder builder = gitSupport().withPluginConfig(myConfig.setFetchAllRefsEnabled(true));
    // native git or JGit, depending on the test suite
    FetchCommand defaultFetchCommand = builder.getDefaultFetchCommand();
    List<FetchSettings.FetchMode> usedFetchModes = new ArrayList<>();
    GitVcsSupport vcs = builder.withFetchCommand((db, fetchURI, settings) -> {
      settings.addListener(new FetchListener() {
        @Override
        public void fetchModeUsed(@NotNull FetchSettings.FetchMode fetchMode) {
          usedFetchModes.add(fetchMode);
        }
      });
      defaultFetchCommand.fetch(db, fetchURI, settings);
    }).build();
    mySupports.add(vcs);
    VcsRoot root = vcsRoot().withFetchUrl(repoDir).build();

    // the commit is not reachable from master, the branch of the state, but from another branch
    vcs.getCollectChangesPolicy().collectChanges(root, masterState(commits.get(0)), masterState(otherBranchCommit), CheckoutRules.DEFAULT);

    then(usedFetchModes).containsExactly(FetchSettings.FetchMode.FETCH_REF_SPECS, FetchSettings.FetchMode.FETCH_ALL_REFS);
  }

  public void branch_created_after_old_state_and_already_fetched_past_new_state_is_not_fetched_again() throws Exception {
    File repoDir = myTempFiles.createTempDir();
    List<RevCommit> commits = createLinearHistory(repoDir, 3);
    try (Git git = Git.open(repoDir)) {
      git.branchCreate().setName("feature").setStartPoint(commits.get(2)).call();
    }
    GitVcsSupport vcs = git();
    VcsRoot root = vcsRoot().withFetchUrl(repoDir).build();

    // another VCS root sharing the clone has fetched the new branch further
    vcs.getCollectChangesPolicy().collectChanges(root, masterState(commits.get(0)), masterAndFeatureState(commits.get(0), commits.get(2)), CheckoutRules.DEFAULT);
    // any fetch fails from now on
    FileUtil.delete(repoDir);

    List<ModificationData> changes = vcs.getCollectChangesPolicy().collectChanges(root, masterState(commits.get(0)),
                                                                                  masterAndFeatureState(commits.get(0), commits.get(1)), CheckoutRules.DEFAULT);

    then(changes).extracting(ModificationData::getVersion).containsExactly(commits.get(1).name());
    Repository clone = vcs.getRepositoryManager().openRepository(new URIish(repoDir.getCanonicalPath()));
    then(clone.exactRef("refs/heads/feature").getObjectId().name()).isEqualTo(commits.get(2).name());
  }

  public void branch_moved_back_by_force_push_is_moved_back_in_local_clone() throws Exception {
    File repoDir = myTempFiles.createTempDir();
    List<RevCommit> commits = createLinearHistory(repoDir, 4);
    GitVcsSupport vcs = git();
    VcsRoot root = vcsRoot().withFetchUrl(repoDir).build();

    vcs.getCollectChangesPolicy().collectChanges(root, masterState(commits.get(0)), masterState(commits.get(3)), CheckoutRules.DEFAULT);
    then(localMasterRevision(vcs, repoDir)).isEqualTo(commits.get(3).name());

    try (Git git = Git.open(repoDir)) {
      git.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef(commits.get(1).name()).call();
    }
    vcs.getCollectChangesPolicy().collectChanges(root, masterState(commits.get(3)), masterState(commits.get(1)), CheckoutRules.DEFAULT);

    then(localMasterRevision(vcs, repoDir)).isEqualTo(commits.get(1).name());
  }

  public void prepare_fetches_missing_commits_so_that_collecting_changes_does_not_fetch() throws Exception {
    File repoDir = myTempFiles.createTempDir();
    List<RevCommit> commits = createLinearHistory(repoDir, 3);
    GitVcsSupport vcs = git();
    VcsRoot root = vcsRoot().withFetchUrl(repoDir).build();

    CompletableFuture<Void> preparation = vcs.getCollectChangesPolicy().prepareForCollectingChanges(root, masterState(commits.get(2)));
    preparation.get(1, TimeUnit.MINUTES);
    then(localMasterRevision(vcs, repoDir)).isEqualTo(commits.get(2).name());

    // any fetch fails from now on
    FileUtil.delete(repoDir);

    List<ModificationData> changes = vcs.getCollectChangesPolicy().collectChanges(root, masterState(commits.get(0)), masterState(commits.get(2)), CheckoutRules.DEFAULT);
    then(changes).extracting(ModificationData::getVersion).containsExactly(commits.get(2).name(), commits.get(1).name());
  }

  public void prepare_completes_at_once_when_local_clone_has_the_commits() throws Exception {
    File repoDir = myTempFiles.createTempDir();
    List<RevCommit> commits = createLinearHistory(repoDir, 2);
    GitVcsSupport vcs = git();
    VcsRoot root = vcsRoot().withFetchUrl(repoDir).build();
    vcs.getCollectChangesPolicy().collectChanges(root, masterState(commits.get(0)), masterState(commits.get(1)), CheckoutRules.DEFAULT);

    CompletableFuture<Void> preparation = vcs.getCollectChangesPolicy().prepareForCollectingChanges(root, masterState(commits.get(1)));

    then(preparation.isDone()).isTrue();
    preparation.get();
  }

  public void prepare_completes_at_once_when_local_clone_has_fetched_the_branch_past_the_revision() throws Exception {
    File repoDir = myTempFiles.createTempDir();
    List<RevCommit> commits = createLinearHistory(repoDir, 3);
    GitVcsSupport vcs = git();
    VcsRoot root = vcsRoot().withFetchUrl(repoDir).build();
    // another VCS root sharing the clone has fetched the branch further
    vcs.getCollectChangesPolicy().collectChanges(root, masterState(commits.get(0)), masterState(commits.get(2)), CheckoutRules.DEFAULT);
    // any fetch fails from now on
    FileUtil.delete(repoDir);

    CompletableFuture<Void> preparation = vcs.getCollectChangesPolicy().prepareForCollectingChanges(root, masterState(commits.get(1)));

    then(preparation.isDone()).isTrue();
    preparation.get();
    then(localMasterRevision(vcs, repoDir)).isEqualTo(commits.get(2).name());
  }

  public void prepare_fetches_branch_moved_to_another_line_of_history() throws Exception {
    File repoDir = myTempFiles.createTempDir();
    List<RevCommit> commits = createLinearHistory(repoDir, 2);
    RevCommit otherLine;
    try (Git git = Git.open(repoDir)) {
      git.checkout().setCreateBranch(true).setName("other").setStartPoint(commits.get(0)).call();
      FileUtil.writeFileAndReportErrors(new File(repoDir, "file.txt"), "other line");
      git.add().addFilepattern(".").call();
      otherLine = git.commit().setMessage("other line").call();
    }
    GitVcsSupport vcs = git();
    VcsRoot root = vcsRoot().withFetchUrl(repoDir).build();
    RepositoryStateData bothLines = createVersionState("refs/heads/master", map("refs/heads/master", commits.get(1).name(),
                                                                                "refs/heads/other", otherLine.name()));
    vcs.getCollectChangesPolicy().prepareForCollectingChanges(root, bothLines).get(1, TimeUnit.MINUTES);

    // a force push moves the branch to a commit the local clone has, but not among the commits of the local branch
    try (Git git = Git.open(repoDir)) {
      git.branchCreate().setName("master").setForce(true).setStartPoint(otherLine).call();
    }
    vcs.getCollectChangesPolicy().prepareForCollectingChanges(root, masterState(otherLine)).get(1, TimeUnit.MINUTES);

    then(localMasterRevision(vcs, repoDir)).isEqualTo(otherLine.name());
  }

  public void prepare_waits_for_write_lock_of_local_clone_longer_than_collecting_changes_does() throws Exception {
    myConfig.setRepositoryWriteLockTimeoutSeconds(1);
    File repoDir = myTempFiles.createTempDir();
    List<RevCommit> commits = createLinearHistory(repoDir, 2);
    GitVcsSupport vcs = git();
    VcsRoot root = vcsRoot().withFetchUrl(repoDir).build();
    vcs.getCurrentState(root); // creates the local clone

    CompletableFuture<Void> preparation;
    try (WriteLockHolder ignored = new WriteLockHolder(vcs, repoDir)) {
      preparation = vcs.getCollectChangesPolicy().prepareForCollectingChanges(root, masterState(commits.get(1)));
      ThreadUtil.sleep(2000); // longer than the write lock timeout of collecting changes
      then(preparation.isDone()).as("the preparation waits for the write lock rather than fails").isFalse();
    }

    preparation.get(1, TimeUnit.MINUTES);
    then(localMasterRevision(vcs, repoDir)).isEqualTo(commits.get(1).name());
  }

  public void prepare_fails_when_write_lock_of_local_clone_is_held_longer_than_allowed() throws Exception {
    setInternalProperty(GitCollectChangesPolicy.PREPARE_WRITE_LOCK_TIMEOUT, "500"); // milliseconds
    File repoDir = myTempFiles.createTempDir();
    List<RevCommit> commits = createLinearHistory(repoDir, 2);
    GitVcsSupport vcs = git();
    VcsRoot root = vcsRoot().withFetchUrl(repoDir).build();
    vcs.getCurrentState(root); // creates the local clone

    try (WriteLockHolder ignored = new WriteLockHolder(vcs, repoDir)) {
      CompletableFuture<Void> preparation = vcs.getCollectChangesPolicy().prepareForCollectingChanges(root, masterState(commits.get(1)));

      then(catchThrowable(() -> preparation.get(30, TimeUnit.SECONDS))).isInstanceOf(ExecutionException.class).hasStackTraceContaining("Write lock timeout");
    }
  }

  public void unloading_plugin_stops_preparation_waiting_for_write_lock_of_local_clone() throws Exception {
    File repoDir = myTempFiles.createTempDir();
    List<RevCommit> commits = createLinearHistory(repoDir, 2);
    GitVcsSupport vcs = git();
    VcsRoot root = vcsRoot().withFetchUrl(repoDir).build();
    vcs.getCurrentState(root); // creates the local clone

    try (WriteLockHolder lockHolder = new WriteLockHolder(vcs, repoDir)) {
      CompletableFuture<Void> preparation = vcs.getCollectChangesPolicy().prepareForCollectingChanges(root, masterState(commits.get(1)));
      WaitForAssertions.doWaitForAssert(lockHolder::hasWaiters);

      vcs.dispose();

      then(preparation).isCompletedExceptionally();
      then(lockHolder.hasWaiters()).as("the thread of the preparation stops waiting for the write lock").isFalse();
    }
  }

  public void prepare_does_nothing_when_disabled() throws Exception {
    setInternalProperty(GitCollectChangesPolicy.PREPARE_FOR_COLLECTING_CHANGES_ENABLED, "false");
    File repoDir = myTempFiles.createTempDir();
    List<RevCommit> commits = createLinearHistory(repoDir, 1);
    GitVcsSupport vcs = git();
    VcsRoot root = vcsRoot().withFetchUrl(repoDir).build();
    // a fetch would fail
    FileUtil.delete(repoDir);

    CompletableFuture<Void> preparation = vcs.getCollectChangesPolicy().prepareForCollectingChanges(root, masterState(commits.get(0)));

    then(preparation.isDone()).isTrue();
    preparation.get();
  }

  public void prepare_fails_when_fetch_fails() throws Exception {
    File repoDir = myTempFiles.createTempDir();
    List<RevCommit> commits = createLinearHistory(repoDir, 1);
    GitVcsSupport vcs = git();
    VcsRoot root = vcsRoot().withFetchUrl(repoDir).build();
    FileUtil.delete(repoDir);

    CompletableFuture<Void> preparation = vcs.getCollectChangesPolicy().prepareForCollectingChanges(root, masterState(commits.get(0)));

    then(catchThrowable(() -> preparation.get(1, TimeUnit.MINUTES))).isInstanceOf(ExecutionException.class);
  }

  @NotNull
  private List<RevCommit> createLinearHistory(@NotNull File repoDir, int commitsCount) throws Exception {
    List<RevCommit> commits = new ArrayList<>();
    try (Git git = Git.init().setDirectory(repoDir).call()) {
      File file = new File(repoDir, "file.txt");
      for (int i = 0; i < commitsCount; i++) {
        FileUtil.writeFileAndReportErrors(file, String.valueOf(i));
        git.add().addFilepattern(".").call();
        commits.add(git.commit().setMessage("commit " + i).call());
      }
    }
    return commits;
  }

  @NotNull
  private static RepositoryStateData masterState(@NotNull RevCommit commit) {
    return createVersionState("refs/heads/master", map("refs/heads/master", commit.name()));
  }

  @NotNull
  private static RepositoryStateData masterAndFeatureState(@NotNull RevCommit master, @NotNull RevCommit feature) {
    return createVersionState("refs/heads/master", map("refs/heads/master", master.name(), "refs/heads/feature", feature.name()));
  }

  @NotNull
  private static String localMasterRevision(@NotNull GitVcsSupport vcs, @NotNull File repoDir) throws Exception {
    Repository clone = vcs.getRepositoryManager().openRepository(new URIish(repoDir.getCanonicalPath()));
    return clone.exactRef("refs/heads/master").getObjectId().name();
  }

  private GitVcsSupport git() {
    GitVcsSupport support = gitSupport().withPluginConfig(myConfig).build();
    mySupports.add(support);
    return support;
  }

  /**
   * Holds the write lock of the local clone of the repository in another thread until closed
   */
  private static final class WriteLockHolder implements AutoCloseable {
    private final ReentrantLock myLock;
    private final CountDownLatch myRelease = new CountDownLatch(1);
    private final Thread myThread;

    private WriteLockHolder(@NotNull GitVcsSupport vcs, @NotNull File repoDir) throws Exception {
      myLock = vcs.getRepositoryManager().getWriteLock(vcs.getRepositoryManager().getMirrorDir(new URIish(repoDir.getCanonicalPath()).toString()));
      CountDownLatch locked = new CountDownLatch(1);
      myThread = new Thread(() -> {
        myLock.lock();
        try {
          locked.countDown();
          myRelease.await();
        } catch (InterruptedException ignored) {
        } finally {
          myLock.unlock();
        }
      });
      myThread.start();
      then(locked.await(1, TimeUnit.MINUTES)).isTrue();
    }

    private boolean hasWaiters() {
      return myLock.hasQueuedThreads();
    }

    @Override
    public void close() throws InterruptedException {
      myRelease.countDown();
      myThread.join();
    }
  }
}