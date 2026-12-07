package jetbrains.buildServer.buildTriggers.vcs.git;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.io.File;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import jetbrains.buildServer.util.TimeIntervalAction;
import org.jetbrains.annotations.NotNull;

/**
 * The revisions of ref tips which a fetch of all refs into a local clone did not find: no ref of the remote repository contained them,
 * so fetching all refs again would not find them in the refs of a state either, whichever VCS root collects changes up to it, see {@link CommitLoaderImpl}.
 * They are remembered whoever fetched all refs, and consulted only for a caller which takes a new state after the error or needs no revisions of an out-of-date state,
 * see {@link FetchContext#failingFastOnMovedTips()}.
 * <p>
 * A revision is remembered for {@link ServerPluginConfig#getMissingTipsCacheTtlMillis()} since the fetch which did not find it, and so is whether that fetch
 * fetched the tags: a fetch without the tags does not prove that a fetch with them, which a tag containing the revision could help, would not find it.
 * <p>
 * The configuration is read again every {@link #CONFIGURATION_CHECK_INTERVAL_MILLIS}, and the cache is created anew, empty, only when the configuration changes.
 */
public class MissingTipsCache {
  private static final long CONFIGURATION_CHECK_INTERVAL_MILLIS = TimeUnit.SECONDS.toMillis(30);

  private final ServerPluginConfig myConfig;
  private final AtomicReference<CacheState> myState;
  private final TimeIntervalAction myConfigurationCheck;

  public MissingTipsCache(@NotNull ServerPluginConfig config) {
    myConfig = config;
    myState = new AtomicReference<>(new CacheState(readConfiguration()));
    myConfigurationCheck = new TimeIntervalAction(CONFIGURATION_CHECK_INTERVAL_MILLIS, this::updateState);
  }

  /**
   * @param tagsNeeded whether the fetch of all refs the caller would make fetches the tags
   * @return true if a fetch of all refs into the clone did not find the revision recently, and it fetched the tags if they are needed
   */
  public boolean isMissing(@NotNull File cloneDir, @NotNull String revision, boolean tagsNeeded) {
    CacheState state = getState();
    if (!state.myConfiguration.isEnabled()) return false;
    Boolean tagsFetched = state.myCache.getIfPresent(key(cloneDir, revision));
    return tagsFetched != null && (tagsFetched || !tagsNeeded);
  }

  /**
   * Remembers that a fetch of all refs into the clone did not find the revision
   */
  public void rememberMissing(@NotNull File cloneDir, @NotNull String revision, boolean tagsFetched) {
    CacheState state = getState();
    if (!state.myConfiguration.isEnabled()) return;
    List<String> key = key(cloneDir, revision);
    // a fetch without the tags does not replace what a fetch with them found out
    if (!tagsFetched && Boolean.TRUE.equals(state.myCache.getIfPresent(key))) return;
    state.myCache.put(key, tagsFetched);
  }

  /**
   * @return true if no revision is remembered, the expired ones are not counted
   */
  public boolean isEmpty() {
    Cache<List<String>, Boolean> cache = getState().myCache;
    // an expired entry stays in the estimated size until the maintenance which reads and writes run removes it
    cache.cleanUp();
    return cache.estimatedSize() == 0;
  }

  /**
   * Forgets all the revisions, see {@link ResetMissingTipsCacheHandler}
   */
  public void reset() {
    myState.set(new CacheState(readConfiguration()));
  }

  @NotNull
  private CacheState getState() {
    myConfigurationCheck.execute();
    return myState.get();
  }

  private void updateState() {
    Configuration configuration = readConfiguration();
    if (!myState.get().myConfiguration.equals(configuration)) {
      myState.set(new CacheState(configuration));
    }
  }

  @NotNull
  private Configuration readConfiguration() {
    return new Configuration(myConfig.getMissingTipsCacheTtlMillis(), myConfig.getMissingTipsCacheSize());
  }

  @NotNull
  private static Cache<List<String>, Boolean> createCache(@NotNull Configuration configuration) {
    return Caffeine.newBuilder()
                   .executor(Runnable::run)
                   // since the fetch which did not find the revision: looking it up again does not make it more likely to be still missing
                   .expireAfterWrite(configuration.myTtlMillis, TimeUnit.MILLISECONDS)
                   .maximumSize(configuration.myMaximumSize)
                   .build();
  }

  @NotNull
  private static List<String> key(@NotNull File cloneDir, @NotNull String revision) {
    return Arrays.asList(cloneDir.getAbsolutePath(), revision);
  }

  private static final class Configuration {
    private final long myTtlMillis;
    private final int myMaximumSize;

    private Configuration(long ttlMillis, int maximumSize) {
      // the cache of a disabled configuration keeps nothing, it is not used anyway
      myTtlMillis = Math.max(0, ttlMillis);
      myMaximumSize = Math.max(0, maximumSize);
    }

    private boolean isEnabled() {
      return myTtlMillis > 0 && myMaximumSize > 0;
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) return true;
      if (!(o instanceof Configuration)) return false;
      Configuration that = (Configuration)o;
      return myTtlMillis == that.myTtlMillis && myMaximumSize == that.myMaximumSize;
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(myTtlMillis) + myMaximumSize;
    }
  }

  private static final class CacheState {
    private final Configuration myConfiguration;
    private final Cache<List<String>, Boolean> myCache;

    private CacheState(@NotNull Configuration configuration) {
      myConfiguration = configuration;
      myCache = createCache(configuration);
    }
  }
}
