package jetbrains.buildServer.buildTriggers.vcs.git.tests;

import java.io.File;
import java.util.concurrent.TimeUnit;
import jetbrains.buildServer.BaseTestCase;
import jetbrains.buildServer.buildTriggers.vcs.git.MissingTipsCache;
import jetbrains.buildServer.buildTriggers.vcs.git.ResetMissingTipsCacheHandler;
import jetbrains.buildServer.buildTriggers.vcs.git.ServerPluginConfig;
import org.mockito.Mockito;
import org.testng.annotations.Test;

import static org.assertj.core.api.BDDAssertions.then;

public class ResetMissingTipsCacheHandlerTest extends BaseTestCase {
  @Test
  public void reset_clears_missing_tips_cache() {
    ServerPluginConfig config = Mockito.mock(ServerPluginConfig.class);
    Mockito.doReturn(TimeUnit.MINUTES.toMillis(5)).when(config).getMissingTipsCacheTtlMillis();
    Mockito.doReturn(100).when(config).getMissingTipsCacheSize();
    MissingTipsCache cache = new MissingTipsCache(config);
    ResetMissingTipsCacheHandler handler = new ResetMissingTipsCacheHandler(cache);
    File cloneDir = new File("git-test");

    cache.rememberMissing(cloneDir, "revision", true);

    then(handler.listCaches()).containsExactly("git missing ref tips cache");
    then(handler.isEmpty("git missing ref tips cache")).isFalse();
    then(cache.isMissing(cloneDir, "revision", true)).isTrue();

    handler.resetCache("git missing ref tips cache");

    then(handler.isEmpty("git missing ref tips cache")).isTrue();
    then(cache.isMissing(cloneDir, "revision", true)).isFalse();
  }

  @Test
  public void missing_tips_cache_is_empty_once_its_revisions_expire_without_other_lookups() {
    ServerPluginConfig config = Mockito.mock(ServerPluginConfig.class);
    Mockito.doReturn(TimeUnit.SECONDS.toMillis(1)).when(config).getMissingTipsCacheTtlMillis();
    Mockito.doReturn(100).when(config).getMissingTipsCacheSize();
    MissingTipsCache cache = new MissingTipsCache(config);
    ResetMissingTipsCacheHandler handler = new ResetMissingTipsCacheHandler(cache);

    cache.rememberMissing(new File("git-test"), "revision", true);
    then(handler.isEmpty("git missing ref tips cache")).isFalse();

    // nothing else reads or writes the cache, which removes the expired entries otherwise
    waitForAssert(() -> then(handler.isEmpty("git missing ref tips cache")).as("the cache once its revision expired").isTrue());
  }
}
