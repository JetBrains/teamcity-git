

package jetbrains.buildServer.buildTriggers.vcs.git;

import java.io.*;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import jetbrains.buildServer.util.FileUtil;
import jetbrains.buildServer.util.RecentEntriesCache;
import jetbrains.buildServer.util.StringPool;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Revisions cache for single repository.
 * ThreadSafe.
 */
public final class RepositoryRevisionCache {
  private final ServerPluginConfig myConfig;
  private final File myRepositoryDir;
  private final RevisionCacheType myType;
  private final RecentEntriesCache<String, Boolean> myCache;//revision (SHA) -> does this repository have such revision
  private final AtomicLong myResetCounter = new AtomicLong(0);

  public RepositoryRevisionCache(@NotNull ServerPluginConfig config,
                                 @NotNull File repositoryDir,
                                 @NotNull RevisionCacheType type,
                                 int cacheSize) {
    myConfig = config;
    myRepositoryDir = repositoryDir;
    myType = type;
    myCache = new RecentEntriesCache<>(cacheSize);
  }

  /**
   * @return true if repository has revision, false if doesn't, null if there is no data on this revision
   */
  @Nullable
  public Boolean hasRevision(@NotNull String revision) {
    return myCache.get(revision);
  }


  public void saveRevision(@NotNull String revision, boolean has, long expectedResetCounter) throws IOException {
    synchronized (myCache) {
      if (myResetCounter.get() != expectedResetCounter)
        return;
      Boolean existing = hasRevision(revision);
      if (existing == null || has != existing) {
        saveRevision(revision, has);
        write();
      }
    }
  }


  private void saveRevision(@NotNull String revision, boolean has) {
    myCache.put(StringPool.getFromPool(revision), has);
  }


  void resetNegativeEntries() throws IOException {
    synchronized (myCache) {
      myResetCounter.incrementAndGet();
      AtomicBoolean updated = new AtomicBoolean(false);
      myCache.removeValues(hasValue -> {
        if (!hasValue) {
          updated.set(true);
          return true;
        } else {
          return false;
        }
      });
      if (updated.get())
        write();
    }
  }


  void resetNegativeEntries(@NotNull Predicate<String> containsRevision) throws IOException {
    List<String> negativeRevisions = new ArrayList<>();
    long resetCounter;
    synchronized (myCache) {
      //we should increment reset counter even if no negative entries are cached,
      //because concurrent map-full-path might be about to cache the commit
      resetCounter = myResetCounter.incrementAndGet();
      myCache.forEachEntry((revision, contains) -> {
        if (Boolean.FALSE.equals(contains))
          negativeRevisions.add(revision);
        return true;
      });
    }

    //lookups read the object database, run them without blocking concurrent hasRevision/saveRevision calls
    List<String> foundRevisions = new ArrayList<>();
    for (String revision : negativeRevisions) {
      if (containsRevision.test(revision))
        foundRevisions.add(revision);
    }
    if (foundRevisions.isEmpty())
      return;

    synchronized (myCache) {
      //another reset during the lookups (e.g. the clone was removed) makes their results stale
      if (myResetCounter.get() != resetCounter)
        return;
      //instead of removing negative entries - turn them into positive, this saves 1 commit lookup;
      //skip entries evicted or changed during the lookups
      boolean updated = false;
      for (String revision : foundRevisions) {
        if (Boolean.FALSE.equals(hasRevision(revision))) {
          saveRevision(revision, true);
          updated = true;
        }
      }
      if (updated)
        write();
    }
  }


  public void reset() {
    synchronized (myCache) {
      myResetCounter.incrementAndGet();
      myCache.clear();
      FileUtil.delete(getCacheFile(myRepositoryDir, myType));
    }
  }


  public long getResetCounter() {
    return myResetCounter.get();
  }


  private void write() throws IOException {
    if (!myConfig.persistentCacheEnabled()) {
      FileUtil.delete(getCacheFile(myRepositoryDir, myType));
      return;
    }

    File cache = getCacheFile(myRepositoryDir, myType);
    cache.getParentFile().mkdirs();
    try (PrintStream printer = new PrintStream(new BufferedOutputStream(new FileOutputStream(cache)))) {
      myCache.forEachEntry((revision, contains) -> {
        if (contains != null) {
          printer.print(contains ? '+' : '-');
          printer.print(revision);
          printer.println();
        }
        return true;
      });
    }
  }


  public boolean equals(Object o) {
    if (!(o instanceof RepositoryRevisionCache))
      return false;

    RepositoryRevisionCache other = (RepositoryRevisionCache) o;
    if (myType != other.myType)
      return false;

    if (!myRepositoryDir.equals(other.myRepositoryDir))
      return false;

    Set<String> processed = new HashSet<>();
    for (String revision : myCache.keySet()) {
      Boolean contains1 = hasRevision(revision);
      Boolean contains2 = other.hasRevision(revision);
      if (!Objects.equals(contains1, contains2))
        return false;
      processed.add(revision);
    }
    for (String revision : other.myCache.keySet()) {
      if (processed.add(revision) && other.hasRevision(revision) != null)
        return false;
    }
    return true;
  }


  @Override
  public String toString() {
    return myRepositoryDir.getAbsolutePath() + " " + myCache.toString();
  }


  @NotNull
  public static RepositoryRevisionCache read(@NotNull ServerPluginConfig config,
                                             @NotNull File repositoryDir,
                                             @NotNull RevisionCacheType type,
                                             int size) throws IOException {
    File cache = getCacheFile(repositoryDir, type);
    if (cache.isFile()) {
      RepositoryRevisionCache result = new RepositoryRevisionCache(config, repositoryDir, type, size);
      for (String line : FileUtil.readFile(cache)) {
        if (!line.isEmpty()) {
          char c = line.charAt(0);
          switch (c) {
            case '+':
              result.saveRevision(line.substring(1), true);
              break;
            case '-':
              result.saveRevision(line.substring(1), false);
              break;
            default:
              throw new IOException("Bad cache line '" + line + "'");
          }
        }
      }
      return result;
    } else {
      return new RepositoryRevisionCache(config, repositoryDir, type, size);
    }
  }


  @NotNull
  public static File getCacheFile(@NotNull File repositoryDir, @NotNull RevisionCacheType type) {
    File cachesDir = new File(repositoryDir, "caches");
    return new File(cachesDir, type.getFileName());
  }
}
