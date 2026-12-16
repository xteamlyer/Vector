/*
 * This file is part of LSPosed.
 *
 * LSPosed is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * LSPosed is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with LSPosed.  If not, see <https://www.gnu.org/licenses/>.
 *
 * Copyright (C) 2020 EdXposed Contributors
 * Copyright (C) 2021 LSPosed Contributors
 */

package org.lsposed.manager.repo;

import android.content.res.Resources;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;

import org.lsposed.manager.App;
import org.lsposed.manager.R;
import org.lsposed.manager.repo.model.OnlineModule;
import org.lsposed.manager.repo.model.Release;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import okhttp3.Call;
import okhttp3.CacheControl;
import okhttp3.OkHttpClient;
import okhttp3.Callback;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

public class RepoLoader {
    private static RepoLoader instance = null;
    // Catalogue loads serialize disk and network I/O without holding the state monitor.
    private final Object catalogueLock = new Object();
    private final Gson gson = new Gson();
    private volatile Map<String, OnlineModule> onlineModules = new ConcurrentHashMap<>();
    private volatile Map<String, ModuleVersion> latestVersion = new ConcurrentHashMap<>();

    public static class ModuleVersion {
        public String versionName;
        public long versionCode;

        private ModuleVersion(long versionCode, String versionName) {
            this.versionName = versionName;
            this.versionCode = versionCode;
        }

        public boolean upgradable(long versionCode, String versionName) {
            return this.versionCode > versionCode || (this.versionCode == versionCode && !versionName.replace(' ', '_').equals(this.versionName));
        }

    }

    private static final class Source {
        final String key;
        final Path file;
        final String[] hosts;

        Source(String key) {
            this.key = "site".equals(key) || "mirror".equals(key) ? key : "auto";
            hosts = "mirror".equals(this.key) ? new String[]{MIRROR, SITE} : new String[]{SITE, MIRROR};
            file = Paths.get(App.getInstance().getFilesDir().getAbsolutePath(),
                    "auto".equals(this.key) ? "repo.json" : "repo-" + this.key + ".json");
        }
    }

    // Treat each switch as a new generation, including A -> B -> A.
    private volatile Source source = new Source(App.getPreferences().getString("repo_source", "auto"));

    public void setSource(String key) {
        Source next = new Source(key);
        synchronized (this) {
            if (source.key.equals(next.key)) return;
            source = next;
            loadedSource = null;
            onlineModules = new ConcurrentHashMap<>();
            latestVersion = new ConcurrentHashMap<>();
        }
        App.getExecutorService().execute(() -> loadLocalData(next, true));
    }
    private final Set<RepoListener> listeners = ConcurrentHashMap.newKeySet();
    private volatile Source loadedSource;
    private static final String MIRROR = "https://backup.modules.lsposed.org/";
    private static final String SITE = "https://modules.lsposed.org/";
    private static final int MAX_PAGES = 200;
    private final OkHttpClient repoClient = App.getOkHttpClient().newBuilder()
            .addNetworkInterceptor(chain -> {
                Response response = chain.proceed(chain.request());
                if (!response.isSuccessful() && response.code() != 304) {
                    return response.newBuilder().header("Cache-Control", "no-store").build();
                }
                if (response.cacheControl().mustRevalidate()) {
                    return response.newBuilder().header("Cache-Control", "max-age=0").build();
                }
                return response;
            }).build();
    // Each module is mirrored as a GitHub repo under this org; used as a
    // last-resort README source when the JSON API omits it or is unreachable.
    private static final String moduleGithubReadmeUrl = "https://api.github.com/repos/Xposed-Modules-Repo/%s/readme";
    private final Resources resources = App.getInstance().getResources();
    private final String[] channels = resources.getStringArray(R.array.update_channel_values);
    // The preference listener delivers the new value before the preference is persisted.
    private volatile String updateChannel = App.getPreferences().getString("update_channel", channels[0]);

    public boolean isRepoLoaded() {
        return loadedSource == source;
    }

    public static synchronized RepoLoader getInstance() {
        if (instance == null) {
            instance = new RepoLoader();
            App.getExecutorService().submit(() -> instance.loadLocalData(true));
        }
        return instance;
    }

    public void loadRemoteData() {
        Source selected = source;
        synchronized (catalogueLock) {
            if (source == selected) loadRemoteData(selected, true);
        }
    }

    private void loadRemoteData(Source selected, boolean everyPage) {
        Path repoFile = selected.file;
        try {
            Map<String, OnlineModule> modules = new LinkedHashMap<>();
            boolean primaryLoaded = false;
            for (String host : selected.hosts) {
                if (source != selected) return;
                try {
                    OnlineModule[] entries = parseRepoModules(requestString(host + "modules.json", everyPage));
                    if (entries.length == 0) throw new IOException("Empty catalogue");
                    for (OnlineModule entry : entries) modules.put(entry.getName(), entry);
                    primaryLoaded = SITE.equals(host);
                    break;
                } catch (Exception e) {
                    Log.w(App.TAG, "repo: catalogue unavailable at " + host, e);
                }
                // Some deployments expose only the public paginated API on the primary.
                if (SITE.equals(host) && !"auto".equals(selected.key)) {
                    if (readPages(selected, modules, everyPage)) break;
                    modules.clear();
                }
            }
            if (source != selected) return;
            if ("auto".equals(selected.key) && !primaryLoaded) {
                boolean hasSnapshot = !modules.isEmpty();
                if (!readPages(selected, modules, everyPage)) {
                    if (!hasSnapshot) throw new IOException("No complete module catalogue available");
                    mergeCachedUpdates(repoFile, modules);
                }
            }
            if (modules.isEmpty()) throw new IOException("No module catalogue available");
            if (source != selected) return;
            OnlineModule[] result = modules.values().toArray(new OnlineModule[0]);
            saveCatalogue(result, selected);
            replaceRepoModules(result, selected);
        } catch (Exception e) {
            if (source != selected) return;
            Log.w(App.TAG, "repo: keeping the last catalogue", e);
            for (RepoListener listener : listeners) listener.onThrowable(e);
            finishFailedLoad(selected);
        }
    }

    private void saveCatalogue(OnlineModule[] entries, Source selected) {
        Path temporary = null;
        try {
            temporary = Files.createTempFile(selected.file.getParent(), "repo-", ".json");
            Files.write(temporary, gson.toJson(entries).getBytes(StandardCharsets.UTF_8));
            synchronized (this) {
                // Also covers a rapid A -> B -> A switch where the files are the same.
                if (source != selected) return;
                try {
                    Files.move(temporary, selected.file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(temporary, selected.file, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } catch (IOException e) {
            Log.w(App.TAG, "repo: could not save catalogue for " + selected.key, e);
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException e) {
                    Log.w(App.TAG, "repo: could not remove temporary catalogue", e);
                }
            }
        }
    }

    private synchronized void finishFailedLoad(Source selected) {
        if (source != selected) return;
        loadedSource = selected;
        for (RepoListener listener : listeners) listener.onRepoLoaded();
    }

    private boolean readPages(Source selected, Map<String, OnlineModule> modules, boolean force) {
        boolean hasSnapshot = !modules.isEmpty();
        try {
            int pages = 1;
            for (int number = 1; number <= pages; number++) {
                if (source != selected) return false;
                var root = JsonParser.parseString(requestString(
                        SITE + "module-list/" + number + ".json", force)).getAsJsonObject();
                var countValue = root.get("pageCount");
                if (countValue == null || !countValue.isJsonPrimitive() || !countValue.getAsJsonPrimitive().isNumber())
                    throw new IOException("Missing or invalid page count");
                int count = countValue.getAsBigDecimal().intValueExact();
                if (count < number || count > MAX_PAGES || (number > 1 && count != pages))
                    throw new IOException("Invalid module page count: " + count);
                pages = count;
                List<OnlineModule> entries = parseEntries(root.getAsJsonArray("modules"));
                if (entries.isEmpty()) throw new IOException("Empty catalogue page " + number);
                boolean changed = false;
                for (OnlineModule entry : entries) {
                    OnlineModule known = modules.putIfAbsent(entry.getName(), entry);
                    if (known == null || known.correctFrom(entry)) changed = true;
                }
                if (hasSnapshot && !force && !changed && number < pages) {
                    mergeCachedUpdates(selected.file, modules);
                    break;
                }
            }
            return true;
        } catch (Exception e) {
            Log.w(App.TAG, "repo: site catalogue unavailable", e);
            return false;
        }
    }

    private void mergeCachedUpdates(Path file, Map<String, OnlineModule> modules) {
        if (!Files.exists(file)) return;
        try {
            for (OnlineModule cached : parseRepoModules(new String(Files.readAllBytes(file), StandardCharsets.UTF_8))) {
                OnlineModule known = modules.putIfAbsent(cached.getName(), cached);
                if (known != null) known.correctFrom(cached);
            }
        } catch (Exception e) {
            Log.w(App.TAG, "repo: previous catalogue unreadable", e);
        }
    }

    private OnlineModule[] parseRepoModules(String bodyString) throws IOException {
        var root = JsonParser.parseString(bodyString);
        if (!root.isJsonArray()) throw new IOException("Expected a module catalogue array");
        return parseEntries(root.getAsJsonArray()).toArray(new OnlineModule[0]);
    }

    private List<OnlineModule> parseEntries(JsonArray array) throws IOException {
        if (array == null) throw new IOException("Missing module array");
        List<OnlineModule> modules = new ArrayList<>();
        for (JsonElement entry : array) {
            try {
                OnlineModule module = gson.fromJson(entry, OnlineModule.class);
                if (module != null && module.getName() != null && !module.getName().isEmpty()) {
                    modules.add(module);
                }
            } catch (RuntimeException e) {
                Log.w(App.TAG, "repo: skipped an unreadable module entry", e);
            }
        }
        return modules;
    }

    private synchronized void replaceRepoModules(OnlineModule[] repoModules, Source selected) {
        if (source != selected) return;
        Map<String, OnlineModule> modules = new ConcurrentHashMap<>();
        for (OnlineModule module : repoModules) modules.put(module.getName(), module);
        onlineModules = modules;
        Log.i(App.TAG, "repo: loaded " + modules.size() + " modules from " + selected.key);
        updateLatestVersion(modules.values(), selected);
    }

    private String requestString(String url, boolean force) throws IOException {
        Request.Builder request = new Request.Builder().url(url);
        if (force) request.cacheControl(CacheControl.FORCE_NETWORK);
        try (var response = repoClient.newCall(request.build()).execute()) {
            if (!response.isSuccessful()) {
                throw new IOException("Unexpected response " + response.code() + " from " + response.request().url());
            }
            ResponseBody body = response.body();
            if (body == null) {
                throw new IOException("Empty response from " + response.request().url());
            }
            String bodyString = body.string();
            if (bodyString.trim().isEmpty()) {
                throw new IOException("Empty response from " + response.request().url());
            }
            return bodyString;
        }
    }

    public void loadLocalData(boolean updateRemoteRepo) {
        loadLocalData(source, updateRemoteRepo);
    }

    private void loadLocalData(Source selected, boolean updateRemoteRepo) {
        synchronized (catalogueLock) {
            if (source != selected) return;
            if (!isRepoLoaded() && Files.exists(selected.file)) {
                try {
                    OnlineModule[] modules = parseRepoModules(new String(
                            Files.readAllBytes(selected.file), StandardCharsets.UTF_8));
                    if (modules.length != 0) replaceRepoModules(modules, selected);
                } catch (Exception e) {
                    Log.w(App.TAG, "repo: unreadable cache for " + selected.key, e);
                }
            }
            if (source == selected && (updateRemoteRepo || !isRepoLoaded())) loadRemoteData(selected, false);
        }
    }

    // Called with the state monitor held.
    private void updateLatestVersion(Collection<OnlineModule> modules, Source selected) {
        String channel = updateChannel;
        Map<String, ModuleVersion> versions = new ConcurrentHashMap<>();
        for (var module : modules) {
            String release = module.getLatestRelease();
            if (channel.equals(channels[1]) && module.getLatestBetaRelease() != null && !module.getLatestBetaRelease().isEmpty()) {
                release = module.getLatestBetaRelease();
            } else if (channel.equals(channels[2])) {
                if (module.getLatestSnapshotRelease() != null && !module.getLatestSnapshotRelease().isEmpty())
                    release = module.getLatestSnapshotRelease();
                else if (module.getLatestBetaRelease() != null && !module.getLatestBetaRelease().isEmpty())
                    release = module.getLatestBetaRelease();
            }
            if (release == null || release.isEmpty()) continue;
            var splits = release.split("-", 2);
            if (splits.length < 2) continue;
            long verCode;
            String verName;
            try {
                verCode = Long.parseLong(splits[0]);
                verName = splits[1];
            } catch (NumberFormatException ignored) {
                continue;
            }
            String pkgName = module.getName();
            versions.put(pkgName, new ModuleVersion(verCode, verName));
        }
        if (source != selected) return;
        latestVersion = versions;
        loadedSource = selected;
        for (RepoListener listener : listeners) {
            listener.onRepoLoaded();
        }
    }

    public synchronized void updateLatestVersion(String channel) {
        updateChannel = channel;
        if (isRepoLoaded()) updateLatestVersion(onlineModules.values(), source);
    }

    @Nullable
    public ModuleVersion getModuleLatestVersion(String packageName) {
        return isRepoLoaded() ? latestVersion.getOrDefault(packageName, null) : null;
    }

    @Nullable
    public List<Release> getReleases(String packageName) {
        var channel = updateChannel;
        List<Release> releases = new ArrayList<>();
        if (isRepoLoaded()) {
            var module = onlineModules.get(packageName);
            if (module != null) {
                releases = module.getReleases();
                if (!module.releasesLoaded) {
                    if (channel.equals(channels[1]) && module.getBetaReleases() != null && !module.getBetaReleases().isEmpty()) {
                        releases = module.getBetaReleases();
                    } else if (channel.equals(channels[2]))
                        if (module.getSnapshotReleases() != null && !module.getSnapshotReleases().isEmpty())
                            releases = module.getSnapshotReleases();
                        else if (module.getBetaReleases() != null && !module.getBetaReleases().isEmpty())
                            releases = module.getBetaReleases();
                }
            }
        }
        return releases;
    }

    @Nullable
    public String getLatestReleaseTime(String packageName, String channel) {
        String releaseTime = null;
        if (isRepoLoaded()) {
            var module = onlineModules.get(packageName);
            if (module != null) {
                releaseTime = module.getLatestReleaseTime();
                if (channel.equals(channels[1]) && module.getLatestBetaReleaseTime() != null) {
                    releaseTime = module.getLatestBetaReleaseTime();
                } else if (channel.equals(channels[2]))
                    if (module.getLatestSnapshotReleaseTime() != null)
                        releaseTime = module.getLatestSnapshotReleaseTime();
                    else if (module.getLatestBetaReleaseTime() != null)
                        releaseTime = module.getLatestBetaReleaseTime();
            }
        }
        return releaseTime;
    }

    public void loadRemoteReleases(String packageName) {
        Source selected = source;
        loadRemoteReleases(packageName, 0, selected);
    }

    private void loadRemoteReleases(String packageName, int attempt, Source selected) {
        if (source != selected) return;
        String[] detailRepoUrls = selected.hosts;
        if (attempt >= detailRepoUrls.length) {
            // Every detail mirror failed; fall back to the module's GitHub repo
            // so we can at least recover the README instead of failing outright.
            Log.w(App.TAG, "repo: detail mirrors exhausted for " + packageName + ", falling back to GitHub README");
            loadReadmeFromGithub(selected, packageName, null, new IOException("All module detail mirrors failed for " + packageName));
            return;
        }
        String candidateRepoUrl = detailRepoUrls[attempt];
        Log.i(App.TAG, "repo: loadRemoteReleases " + packageName + " attempt " + attempt + " -> " + candidateRepoUrl);
        repoClient.newCall(new Request.Builder().url(String.format(candidateRepoUrl + "module/%s.json", packageName)).build()).enqueue(new Callback() {
            @Override
            public void onFailure(@NonNull Call call, @NonNull IOException e) {
                Log.w(App.TAG, "repo: detail fetch failed for " + packageName + " from " + call.request().url() + ": " + e.getMessage());
                loadRemoteReleases(packageName, attempt + 1, selected);
            }

            @Override
            public void onResponse(@NonNull Call call, @NonNull Response response) {
                if (!response.isSuccessful()) {
                    Log.w(App.TAG, "repo: detail unexpected response " + response.code() + " for " + packageName + " from " + call.request().url());
                    response.close();
                    loadRemoteReleases(packageName, attempt + 1, selected);
                    return;
                }
                OnlineModule module;
                try (response) {
                    ResponseBody body = response.body();
                    if (body == null) {
                        throw new IOException("Empty response from " + call.request().url());
                    }
                    String bodyString = body.string();
                    if (bodyString.trim().isEmpty()) {
                        throw new IOException("Empty response from " + call.request().url());
                    }
                    module = gson.fromJson(bodyString, OnlineModule.class);
                    if (module == null || !packageName.equals(module.getName())
                            || !publishDetail(packageName, module, selected)) {
                        throw new IOException("Invalid or stale detail from " + call.request().url());
                    }
                } catch (Exception t) {
                    Log.e(App.TAG, "repo: detail parse failed for " + packageName, t);
                    loadRemoteReleases(packageName, attempt + 1, selected);
                    return;
                }
                if (source != selected) return;
                int releaseCount = module.getReleases() == null ? 0 : module.getReleases().size();
                Log.i(App.TAG, "repo: detail loaded for " + packageName + " from " + candidateRepoUrl + ", hasReadme=" + hasReadme(module) + ", releases=" + releaseCount);
                if (hasReadme(module)) {
                    for (RepoListener listener : listeners) {
                        listener.onModuleReleasesLoaded(module);
                    }
                } else {
                    // Detail loaded but carries no README; enrich it from GitHub
                    // before publishing so the README tab is not shown as empty.
                    Log.i(App.TAG, "repo: " + packageName + " detail has no README, fetching from GitHub");
                    loadReadmeFromGithub(selected, packageName, module, null);
                }
            }
        });
    }

    private synchronized boolean publishDetail(String packageName, OnlineModule detail, Source selected) {
        if (source != selected || loadedSource != selected) return false;
        OnlineModule current = onlineModules.get(packageName);
        if (current == null || !current.acceptsDetail(detail)) return false;
        detail.releasesLoaded = true;
        onlineModules.put(packageName, detail);
        // Resolve beta tags and refresh version badges after the detail arrives.
        updateLatestVersion(onlineModules.values(), selected);
        return true;
    }

    private boolean hasReadme(@Nullable OnlineModule module) {
        return module != null && ((module.getReadmeHTML() != null && !module.getReadmeHTML().isEmpty())
                || (module.getReadme() != null && !module.getReadme().isEmpty()));
    }

    // Fetches the module's rendered README from its GitHub repo. When `loaded`
    // is non-null the detail JSON already succeeded (valid releases, README is a
    // bonus) and is always published; when null, the JSON mirrors were
    // unreachable, so we enrich the cached summary and surface `error` only if
    // even the GitHub fetch fails.
    private void loadReadmeFromGithub(Source selected, String packageName, @Nullable OnlineModule loaded, @Nullable Throwable error) {
        if (source != selected) return;
        OnlineModule target = loaded != null ? loaded : onlineModules.get(packageName);
        if (target == null) {
            Log.w(App.TAG, "repo: no cached module to enrich for " + packageName + ", giving up");
            if (error != null) {
                for (RepoListener listener : listeners) {
                    listener.onThrowable(error);
                }
            }
            return;
        }
        App.getOkHttpClient().newCall(new Request.Builder()
                .url(String.format(moduleGithubReadmeUrl, packageName))
                .header("Accept", "application/vnd.github.html+json")
                .build()).enqueue(new Callback() {
            @Override
            public void onFailure(@NonNull Call call, @NonNull IOException e) {
                Log.w(App.TAG, "repo: GitHub README fetch failed for " + packageName + ": " + e.getMessage());
                publishReadmeFallback(selected, packageName, target, null, loaded != null, error);
            }

            @Override
            public void onResponse(@NonNull Call call, @NonNull Response response) {
                String html = null;
                try (response) {
                    if (response.isSuccessful()) {
                        ResponseBody body = response.body();
                        if (body != null) {
                            String bodyString = body.string();
                            if (!bodyString.trim().isEmpty()) {
                                html = bodyString;
                            }
                        }
                    } else {
                        Log.w(App.TAG, "repo: GitHub README unexpected response " + response.code() + " for " + packageName);
                    }
                } catch (Throwable t) {
                    Log.e(App.TAG, "repo: GitHub README read failed for " + packageName, t);
                }
                Log.i(App.TAG, "repo: GitHub README for " + packageName + " -> " + (html != null ? "recovered (" + html.length() + " bytes)" : "unavailable"));
                publishReadmeFallback(selected, packageName, target, html, loaded != null, error);
            }
        });
    }

    private void publishReadmeFallback(Source selected, String packageName, OnlineModule module, @Nullable String readmeHTML, boolean detailLoaded, @Nullable Throwable error) {
        if (source != selected || onlineModules.get(packageName) != module) return;
        if (readmeHTML != null) {
            module.setReadmeHTML(readmeHTML);
            // A newer catalogue/detail may have arrived during the README request.
            if (source != selected || onlineModules.get(packageName) != module) return;
        }
        if (detailLoaded || readmeHTML != null) {
            // The releases are already valid, or we recovered a README: publish
            // the (possibly enriched) module to the UI.
            Log.i(App.TAG, "repo: publishing " + packageName + " (detailLoaded=" + detailLoaded + ", readmeRecovered=" + (readmeHTML != null) + ")");
            for (RepoListener listener : listeners) {
                listener.onModuleReleasesLoaded(module);
            }
        } else if (error != null) {
            Log.w(App.TAG, "repo: nothing to publish for " + packageName + ", reporting failure");
            for (RepoListener listener : listeners) {
                listener.onThrowable(error);
            }
        }
    }

    public void addListener(RepoListener listener) {
        listeners.add(listener);
    }

    public void removeListener(RepoListener listener) {
        listeners.remove(listener);
    }

    @Nullable
    public OnlineModule getOnlineModule(String packageName) {
        return isRepoLoaded() && packageName != null ? onlineModules.get(packageName) : null;
    }

    @Nullable
    public Collection<OnlineModule> getOnlineModules() {
        return isRepoLoaded() ? onlineModules.values() : null;
    }

    public interface RepoListener {
        default void onRepoLoaded() {
        }

        default void onModuleReleasesLoaded(OnlineModule module) {
        }

        default void onThrowable(Throwable t) {
            Log.e(App.TAG, "load repo failed", t);
        }
    }
}
