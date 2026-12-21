using System.Diagnostics;
using System.Globalization;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading.Channels;
using YtUnblock.App.Models;

namespace YtUnblock.App.Services;

/// <summary>
/// Downloads one YouTube video at a time with yt-dlp. yt-dlp is a separate process,
/// so the UI thread is never blocked; the work is serialised by an in-memory queue.
/// Every attempt gets a log next to the media file (&lt;quality&gt;.log).
/// </summary>
public sealed partial class DownloadService : IDisposable
{
    private static readonly TimeSpan NotifyInterval = TimeSpan.FromMilliseconds(600);

    private readonly AppLogger _log;
    private readonly DownloadStore _store;
    private readonly object _gate = new();
    private readonly List<DownloadItem> _items;
    private readonly Queue<DownloadJob> _queue = new();
    private readonly HashSet<string> _cancelRequested = new(StringComparer.Ordinal);
    private readonly Dictionary<string, Process> _processes = new(StringComparer.Ordinal);
    private readonly SemaphoreSlim _queueSignal = new(0);
    private readonly CancellationTokenSource _shutdown = new();
    private readonly Task _worker;
    private bool _disposed;

    public DownloadService(AppLogger log, DownloadStore store)
    {
        _log = log;
        _store = store;
        _items = _store.Load();
        SanitizeLoadedItems();
        _log.Info($"Downloads folder: {_store.Folder}");
        _worker = Task.Run(WorkerAsync);
    }

    /// <summary>
    /// downloads.json is untrusted input: every entry must have a valid video id,
    /// quality and matching key, and its media path is always rebuilt from those
    /// fields instead of trusting the stored FilePath.
    /// </summary>
    private void SanitizeLoadedItems()
    {
        var seen = new HashSet<string>(StringComparer.Ordinal);
        var dropped = 0;
        for (var index = _items.Count - 1; index >= 0; index--)
        {
            var item = _items[index];
            item.VideoId ??= "";
            item.Id ??= "";
            var valid = IsSafeVideoId(item.VideoId)
                        && item.Quality is 360 or 720 or 1080
                        && string.Equals(item.Id, MakeId(item.VideoId, item.Quality), StringComparison.Ordinal)
                        && seen.Add(item.Id);
            if (!valid)
            {
                _items.RemoveAt(index);
                dropped++;
                continue;
            }

            var expected = BuildFilePath(item.VideoId, item.Quality);
            if (!string.Equals(item.FilePath, expected, StringComparison.OrdinalIgnoreCase))
            {
                _log.Warn($"Download index path rebuilt for {item.Id}: stored path is not trusted");
                item.FilePath = expected;
            }

            if (item.Status == DownloadItem.StatusReady && !File.Exists(item.FilePath))
            {
                item.Status = DownloadItem.StatusPaused;
                item.Bytes = 0;
            }
        }

        if (dropped > 0)
        {
            _log.Warn($"Download index: dropped {dropped} invalid entr(y/ies)");
            _store.Save(_items);
        }
    }

    /// <summary>Raised on progress and state changes; may come from a worker thread.</summary>
    public event Action? Changed;

    /// <summary>Raised once per finished job (ready or error); may come from a worker thread.</summary>
    public event Action<DownloadItem>? Finished;

    /// <summary>
    /// Called before one automatic retry of a download that failed with HTTP 502, so the
    /// proxy can clear its dead-node cooldown (BUG-45/70) instead of returning 502 again.
    /// </summary>
    public Action? ResetProxyCooldowns { get; set; }

    public string Folder => _store.Folder;

    public IReadOnlyList<DownloadItem> Snapshot()
    {
        lock (_gate)
        {
            return _items
                .OrderByDescending(item => item.CreatedAt)
                .Select(item => item.Clone())
                .ToList();
        }
    }

    public DownloadItem? Find(string id)
    {
        lock (_gate)
        {
            return _items.FirstOrDefault(item => string.Equals(item.Id, id, StringComparison.Ordinal))?.Clone();
        }
    }

    /// <summary>True when this video already has a finished file of the requested quality.</summary>
    public bool HasReady(string videoId, int quality)
    {
        lock (_gate)
        {
            return _items.Any(item =>
                string.Equals(item.VideoId, videoId, StringComparison.Ordinal)
                && item.Quality == quality
                && item.Status == DownloadItem.StatusReady
                && File.Exists(item.FilePath));
        }
    }

    /// <summary>True while any quality of this video is queued or downloading.</summary>
    public bool IsBusyFor(string videoId)
    {
        lock (_gate)
        {
            return _items.Any(item =>
                string.Equals(item.VideoId, videoId, StringComparison.Ordinal) && item.IsActive);
        }
    }

    public int ActiveCount
    {
        get
        {
            lock (_gate)
            {
                return _items.Count(item => item.IsActive);
            }
        }
    }

    /// <summary>
    /// Queues a download. Returns false with a user-facing reason when it is already
    /// downloaded, already queued, or the request is malformed.
    /// </summary>
    public bool Start(
        string videoId,
        string title,
        string channel,
        int quality,
        int? proxyPort,
        out string message,
        bool auto = false,
        int maxSizeMb = 0)
    {
        message = "";
        if (!IsSafeVideoId(videoId))
        {
            message = "Не удалось определить видео.";
            return false;
        }

        if (quality is not (360 or 720 or 1080))
        {
            message = "Неизвестное качество.";
            return false;
        }

        var id = MakeId(videoId, quality);
        DownloadJob job;

        lock (_gate)
        {
            if (auto)
            {
                // The automatic queue is serial, but a manual download of another
                // quality may already be running: do not duplicate the same video.
                var busy = _items.FirstOrDefault(item =>
                    string.Equals(item.VideoId, videoId, StringComparison.Ordinal) && item.IsActive);
                if (busy is not null)
                {
                    message = "Загрузка этого видео уже идёт.";
                    return false;
                }
            }

            var existing = _items.FirstOrDefault(item => item.Id == id);
            if (existing is not null)
            {
                if (existing.Status == DownloadItem.StatusReady && File.Exists(existing.FilePath))
                {
                    message = "Это видео уже скачано.";
                    return false;
                }

                if (existing.IsActive)
                {
                    message = "Загрузка уже идёт.";
                    return false;
                }

                existing.Title = Trim(title, 300);
                existing.Channel = Trim(channel, 160);
                existing.Status = DownloadItem.StatusQueued;
                existing.Error = "";
                existing.Percent = 0;
                existing.Speed = "";
                existing.Eta = "";
                existing.Phase = "";
                job = new DownloadJob(existing.Id, existing.VideoId, existing.Quality, proxyPort, auto, maxSizeMb);
            }
            else
            {
                var item = new DownloadItem
                {
                    Id = id,
                    VideoId = videoId,
                    Title = Trim(title, 300),
                    Channel = Trim(channel, 160),
                    Quality = quality,
                    FilePath = BuildFilePath(videoId, quality),
                    Status = DownloadItem.StatusQueued,
                    CreatedAt = DateTimeOffset.UtcNow
                };
                _items.Add(item);
                job = new DownloadJob(item.Id, videoId, quality, proxyPort, auto, maxSizeMb);
            }

            _store.Save(_items);
        }

        _log.Info(
            $"Download queued: {id} \"{Trim(title, 120)}\" via {(proxyPort is null ? "direct" : $"proxy 127.0.0.1:{proxyPort}")}" +
            (auto ? $" (automatic, limit {maxSizeMb} MB)" : ""));
        Enqueue(job);
        Notify(force: true);
        return true;
    }

    /// <summary>Cancels an active job and keeps the .part file for --continue.</summary>
    public void Cancel(string id)
    {
        Process? process = null;
        lock (_gate)
        {
            var item = _items.FirstOrDefault(entry => entry.Id == id);
            if (item is null || !item.IsActive)
            {
                return;
            }

            _cancelRequested.Add(id);
            item.Status = DownloadItem.StatusPaused;
            item.Speed = "";
            item.Eta = "";
            item.Phase = "";
            _processes.TryGetValue(id, out process);
            _store.Save(_items);
        }

        if (process is not null)
        {
            KillProcess(process, id);
        }

        _log.Info($"Download cancel requested: {id}");
        Notify(force: true);
    }

    /// <summary>Re-queues a paused/error entry; yt-dlp resumes from the .part file.</summary>
    public bool Resume(string id, int? proxyPort, out string message)
    {
        message = "";
        DownloadJob job;
        lock (_gate)
        {
            var item = _items.FirstOrDefault(entry => entry.Id == id);
            if (item is null)
            {
                message = "Запись не найдена.";
                return false;
            }

            if (item.IsActive)
            {
                message = "Загрузка уже идёт.";
                return false;
            }

            item.Status = DownloadItem.StatusQueued;
            item.Error = "";
            item.Percent = 0;
            item.Speed = "";
            item.Eta = "";
            item.Phase = "";
            // Keep the cancel marker: the process being killed may still be reaping.
            // RunJobAsync clears it when the new attempt actually starts.
            _store.Save(_items);
            job = new DownloadJob(item.Id, item.VideoId, item.Quality, proxyPort);
        }

        _log.Info($"Download resume queued: {id}");
        Enqueue(job);
        Notify(force: true);
        return true;
    }

    /// <summary>Deletes the media file, its .part/.log siblings and the index entry.</summary>
    public bool Delete(string id, out string message)
    {
        message = "";
        Process? process = null;
        DownloadItem? removed = null;

        lock (_gate)
        {
            var item = _items.FirstOrDefault(entry => entry.Id == id);
            if (item is null)
            {
                message = "Запись не найдена.";
                return false;
            }

            if (item.IsActive)
            {
                _cancelRequested.Add(id);
                _processes.TryGetValue(id, out process);
            }

            _items.Remove(item);
            _store.Save(_items);
            removed = item;
        }

        if (process is not null)
        {
            KillProcess(process, id);
        }

        TryDeleteFiles(removed);
        _log.Info($"Download deleted: {id}");
        Notify(force: true);
        return true;
    }

    /// <summary>
    /// Deletes every downloaded quality of one video: index entries, media files and the
    /// video folder. Used by the "watched to 90%" rule.
    /// </summary>
    public int DeleteAllForVideo(string videoId)
    {
        if (!IsSafeVideoId(videoId))
        {
            return 0;
        }

        var removed = new List<DownloadItem>();
        var processes = new List<(Process Process, string Id)>();

        lock (_gate)
        {
            foreach (var item in _items.Where(entry => string.Equals(entry.VideoId, videoId, StringComparison.Ordinal)).ToList())
            {
                if (item.IsActive)
                {
                    _cancelRequested.Add(item.Id);
                    if (_processes.TryGetValue(item.Id, out var process))
                    {
                        processes.Add((process, item.Id));
                    }
                }

                _items.Remove(item);
                removed.Add(item);
            }

            if (removed.Count > 0)
            {
                _store.Save(_items);
            }
        }

        foreach (var (process, id) in processes)
        {
            KillProcess(process, id);
        }

        // Delete only files that belong to our index entries, then remove the
        // folder if it is empty. This keeps an unrelated file in the same folder
        // safe (BUG-92).
        foreach (var item in removed)
        {
            TryDeleteFiles(item);
        }

        TryDeleteVideoFolder(videoId);

        if (removed.Count > 0)
        {
            _log.Info($"Downloads deleted for watched video {videoId}: {removed.Count} entr(y/ies) and the folder");
        }

        Notify(force: true);
        return removed.Count;
    }

    public void Shutdown()
    {
        Process[] processes;
        lock (_gate)
        {
            foreach (var item in _items.Where(entry => entry.IsActive))
            {
                item.Status = DownloadItem.StatusPaused;
                _cancelRequested.Add(item.Id);
            }

            _store.Save(_items);
            processes = _processes.Values.ToArray();
        }

        foreach (var process in processes)
        {
            try
            {
                if (!process.HasExited)
                {
                    process.Kill(entireProcessTree: true);
                }
            }
            catch (Exception ex)
            {
                _log.Warn($"Download process stop failed: {ex.Message}");
            }
        }

        // The main proxy is stopped after this method returns; give the killed
        // yt-dlp children a moment to release their tunnel sockets first.
        foreach (var process in processes)
        {
            try
            {
                process.WaitForExit(2000);
            }
            catch
            {
                // already gone or disposed
            }
        }

        try
        {
            _shutdown.Cancel();
        }
        catch (ObjectDisposedException)
        {
            // already disposed
        }
    }

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        Shutdown();
        _queueSignal.Dispose();
        _shutdown.Dispose();
    }

    private void Enqueue(DownloadJob job)
    {
        lock (_gate)
        {
            _queue.Enqueue(job);
        }

        _queueSignal.Release();
    }

    private async Task WorkerAsync()
    {
        while (!_shutdown.IsCancellationRequested)
        {
            try
            {
                await _queueSignal.WaitAsync(_shutdown.Token).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (ObjectDisposedException)
            {
                break;
            }

            DownloadJob? job;
            lock (_gate)
            {
                job = _queue.Count > 0 ? _queue.Dequeue() : null;
            }

            if (job is null)
            {
                continue;
            }

            try
            {
                await RunJobAsync(job).ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                _log.Error($"Download worker failed for {job.Id}", ex);
                SetStatus(job.Id, DownloadItem.StatusError, $"Сбой загрузчика: {ex.Message}");
            }
        }
    }

    private async Task RunJobAsync(DownloadJob job)
    {
        lock (_gate)
        {
            var found = _items.FirstOrDefault(entry => entry.Id == job.Id);
            if (found is null || found.Status != DownloadItem.StatusQueued)
            {
                _cancelRequested.Remove(job.Id);
                return;
            }

            found.Status = DownloadItem.StatusDownloading;
            found.Error = "";
            found.Speed = "";
            found.Eta = "";
            found.Phase = "";
            found.Percent = 0;
            found.DownloadedBytes = 0;
            found.TotalBytes = 0;
            _cancelRequested.Remove(job.Id);
            _store.Save(_items);
        }

        Notify(force: true);

        var ytDlp = ToolLocator.FindYtDlp();
        if (ytDlp is null)
        {
            SetStatus(job.Id, DownloadItem.StatusError, "yt-dlp.exe не найден рядом с приложением.");
            _log.Error("yt-dlp.exe was not found; expected in the app folder or tools\\");
            return;
        }

        var ffmpeg = ToolLocator.FindFfmpeg();
        var useDefaultClients = false;
        var proxyRetries = 0;

        for (var attempt = 1; ; attempt++)
        {
            // A cancel/delete issued while waiting between attempts must win
            // over the retry and must not resurrect the item as "downloading".
            if (ConsumeCancelIfPending(job.Id))
            {
                _log.Info($"Download paused by user before attempt: {job.Id} (part file kept)");
                Notify(force: true);
                return;
            }

            var result = await RunAttemptAsync(job, ytDlp, ffmpeg, useDefaultClients).ConfigureAwait(false);

            if (result.Canceled)
            {
                _log.Info($"Download paused by user: {job.Id} (part file kept)");
                Notify(force: true);
                return;
            }

            if (result.Success)
            {
                // --max-filesize checks each stream separately (BUG-93). The merged
                // file can still be a little bigger than the limit, so the finished
                // automatic download is checked once more here.
                if (ShouldSkipMergedFile(job, result.Bytes))
                {
                    TryDeletePartialFiles(job, deleteOutput: true);
                    var mergedLimit = job.MaxSizeMb > 0 ? $"{job.MaxSizeMb} МБ" : "лимит";
                    SetStatus(
                        job.Id,
                        DownloadItem.StatusSkippedTooLarge,
                        $"Слишком большое — не скачано (больше {mergedLimit}).");
                    _log.Warn(
                        $"Merged download skipped, larger than {job.MaxSizeMb} MB: {job.Id} | " +
                        $"{FormatBytes(result.Bytes)} > {job.MaxSizeMb * 1024L * 1024} B");

                    DownloadItem skipped;
                    lock (_gate)
                    {
                        var found = _items.FirstOrDefault(entry => entry.Id == job.Id);
                        if (found is null)
                        {
                            return;
                        }

                        skipped = found.Clone();
                    }

                    Finished?.Invoke(skipped);
                    return;
                }

                DownloadItem finished;
                lock (_gate)
                {
                    var found = _items.FirstOrDefault(entry => entry.Id == job.Id);
                    if (found is null)
                    {
                        return;
                    }

                    found.Status = DownloadItem.StatusReady;
                    found.Phase = "";
                    found.Bytes = result.Bytes;
                    found.Error = "";
                    found.Percent = 100;
                    found.Speed = "";
                    found.Eta = "";
                    found.DownloadedBytes = result.Bytes;
                    found.TotalBytes = result.Bytes;
                    _store.Save(_items);
                    finished = found.Clone();
                }

                _log.Info(
                    $"Download ready: {job.Id} {FormatBytes(result.Bytes)} in {result.Elapsed.TotalSeconds:F1} s " +
                    $"({FormatBytes((long)(result.Bytes / Math.Max(0.1, result.Elapsed.TotalSeconds)))}/s average) -> {result.Output}");
                Finished?.Invoke(finished);
                Notify(force: true);
                return;
            }

            // BUG-71: the explicit web,tv client list avoids the visionos pick, but
            // on some YouTube rollouts those clients answer "page needs to be
            // reloaded". Fall back to yt-dlp's default list once instead of
            // failing the download.
            if (!useDefaultClients && NeedsDefaultClients(result.Reason))
            {
                useDefaultClients = true;
                _log.Warn(
                    $"yt-dlp client override failed ({result.Reason}); retrying with default clients: {job.Id}");
                await Task.Delay(500).ConfigureAwait(false);
                if (ConsumeCancelIfPending(job.Id))
                {
                    _log.Info($"Download paused by user during retry delay: {job.Id} (part file kept)");
                    Notify(force: true);
                    return;
                }

                continue;
            }

            // A 502 usually means every CDN node is in the proxy's 10-minute cooldown
            // (BUG-70/45). Clear it and retry instead of failing the download; two
            // retries cover a node that is still being re-probed after the reset.
            if (proxyRetries < 2 && IsProxy502(result.Reason) && ResetProxyCooldowns is not null)
            {
                proxyRetries++;
                ResetProxyCooldowns();
                _log.Warn(
                    $"Download got 502, endpoint cooldowns reset, retry {proxyRetries}/2: {job.Id}");

                lock (_gate)
                {
                    var found = _items.FirstOrDefault(entry => entry.Id == job.Id);
                    if (found is not null && found.Status == DownloadItem.StatusDownloading)
                    {
                        found.Status = DownloadItem.StatusQueued;
                        found.Percent = 0;
                        found.Speed = "";
                        found.Eta = "";
                        found.Phase = "";
                        _store.Save(_items);
                    }
                }

                Notify(force: true);
                await Task.Delay(TimeSpan.FromMilliseconds(1200 * attempt)).ConfigureAwait(false);

                var pausedOrGone = false;
                lock (_gate)
                {
                    var found = _items.FirstOrDefault(entry => entry.Id == job.Id);
                    if (_cancelRequested.Contains(job.Id) || found is null || found.Status != DownloadItem.StatusQueued)
                    {
                        _cancelRequested.Remove(job.Id);
                        pausedOrGone = true;
                    }
                    else
                    {
                        found.Status = DownloadItem.StatusDownloading;
                        _store.Save(_items);
                    }
                }

                if (pausedOrGone)
                {
                    _log.Info($"Download paused/deleted by user during 502 retry delay: {job.Id} (part file kept)");
                    Notify(force: true);
                    return;
                }

                continue;
            }

            if (result.TooLarge)
            {
                TryDeletePartialFiles(job, deleteOutput: true);
                var limit = job.MaxSizeMb > 0 ? $"{job.MaxSizeMb} МБ" : "лимит";
                SetStatus(
                    job.Id,
                    DownloadItem.StatusSkippedTooLarge,
                    $"Слишком большое — не скачано (больше {limit}).");
                _log.Warn($"Download skipped, larger than {job.MaxSizeMb} MB: {job.Id} | {result.Reason}");
            }
            else
            {
                SetStatus(job.Id, DownloadItem.StatusError, result.Reason);
                _log.Warn($"Download failed: {job.Id} exit={result.ExitCode} | {result.Reason}");
            }

            DownloadItem failed;
            lock (_gate)
            {
                var found = _items.FirstOrDefault(entry => entry.Id == job.Id);
                if (found is null)
                {
                    return;
                }

                failed = found.Clone();
            }

            Finished?.Invoke(failed);
            return;
        }
    }

    private async Task<AttemptResult> RunAttemptAsync(
        DownloadJob job,
        string ytDlp,
        string? ffmpeg,
        bool useDefaultClients)
    {
        DownloadItem item;
        lock (_gate)
        {
            var found = _items.FirstOrDefault(entry => entry.Id == job.Id);
            if (found is null)
            {
                return new AttemptResult(false, true, false, "Запись удалена.", 0, TimeSpan.Zero, "", -1);
            }

            item = found;
        }

        var output = item.FilePath;
        var directory = Path.GetDirectoryName(output);
        if (!string.IsNullOrEmpty(directory))
        {
            Directory.CreateDirectory(directory);
        }

        var logPath = Path.ChangeExtension(output, ".log");
        var started = Stopwatch.StartNew();

        var startInfo = new ProcessStartInfo
        {
            FileName = ytDlp,
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            StandardOutputEncoding = Encoding.UTF8,
            StandardErrorEncoding = Encoding.UTF8
        };

        if (job.ProxyPort is int port)
        {
            startInfo.ArgumentList.Add("--proxy");
            startInfo.ArgumentList.Add($"http://127.0.0.1:{port}");
        }

        if (ffmpeg is not null)
        {
            startInfo.ArgumentList.Add("--ffmpeg-location");
            startInfo.ArgumentList.Add(ffmpeg);
        }

        // BUG-71: yt-dlp needs a JavaScript runtime for YouTube's nsig challenge.
        // Deno is preferred, Node.js is a common fallback; both remove the
        // "No supported JavaScript runtime" warning when found.
        var jsRuntime = FindJavaScriptRuntime(ytDlp);
        if (jsRuntime is not null)
        {
            startInfo.ArgumentList.Add("--js-runtimes");
            startInfo.ArgumentList.Add(jsRuntime);
        }

        // BUG-71: without an explicit client list yt-dlp may pick visionos and
        // warn about a missing JavaScript runtime. web+tv expose the regular
        // formats that the download path understands; if this rollout rejects
        // them, RunJobAsync retries once with the default list.
        if (!useDefaultClients)
        {
            startInfo.ArgumentList.Add("--extractor-args");
            startInfo.ArgumentList.Add("youtube:player_client=web,tv");
        }

        // BUG-94: merging video+audio needs ffmpeg. Without it the download can
        // still work when YouTube has a progressive stream; 1080p usually only
        // exists as separate streams, so that case gets a clear message instead.
        var format = ffmpeg is not null
            ? $"bv*[height<={job.Quality}][ext=mp4]+ba[ext=m4a]/bv*[height<={job.Quality}]+ba/b[height<={job.Quality}]"
            : job.Quality > 720
                ? $"b[height<={job.Quality}][height>720][ext=mp4]/b[height<={job.Quality}][height>720]"
                : $"b[height<={job.Quality}][ext=mp4]/b[height<={job.Quality}]";

        startInfo.ArgumentList.Add("-f");
        startInfo.ArgumentList.Add(format);
        if (ffmpeg is not null)
        {
            startInfo.ArgumentList.Add("--merge-output-format");
            startInfo.ArgumentList.Add("mp4");
        }

        startInfo.ArgumentList.Add("--continue");
        startInfo.ArgumentList.Add("--newline");
        startInfo.ArgumentList.Add("--no-playlist");
        startInfo.ArgumentList.Add("--retries");
        startInfo.ArgumentList.Add("3");
        startInfo.ArgumentList.Add("--fragment-retries");
        startInfo.ArgumentList.Add("3");
        if (job.MaxSizeMb > 0)
        {
            startInfo.ArgumentList.Add("--max-filesize");
            startInfo.ArgumentList.Add($"{job.MaxSizeMb}M");
        }
        startInfo.ArgumentList.Add("-o");
        startInfo.ArgumentList.Add(output);
        startInfo.ArgumentList.Add($"https://www.youtube.com/watch?v={job.VideoId}");

        _log.Info(
            $"Download start: {job.Id} | quality {job.Quality}p | " +
            (job.ProxyPort is int p ? $"proxy 127.0.0.1:{p}" : "no proxy") +
            (job.MaxSizeMb > 0 ? $" | limit {job.MaxSizeMb} MB" : "") +
            $" | ffmpeg {(ffmpeg is null ? "not found (progressive only)" : ffmpeg)}" +
            $" | clients {(useDefaultClients ? "default" : "web,tv")}" +
            $" | js {(jsRuntime ?? "none")}" +
            $" | format {format}");

        using var process = new Process { StartInfo = startInfo };
        StreamWriter? logWriter = null;
        // Both stdout and stderr pumps enqueue lines into one channel; a single
        // writer task owns the StreamWriter, so the pipes never block on disk I/O
        // and two pumps can never corrupt the log file.
        var logChannel = Channel.CreateUnbounded<string>(new UnboundedChannelOptions
        {
            SingleReader = true,
            SingleWriter = false
        });
        Task? logTask = null;

        async Task FinishLogAsync()
        {
            logChannel.Writer.TryComplete();
            if (logTask is not null)
            {
                try
                {
                    await logTask.ConfigureAwait(false);
                }
                catch
                {
                    // logging is best effort
                }
            }

            try
            {
                logWriter?.Dispose();
            }
            catch
            {
                // ignore dispose races with a failed create
            }

            logWriter = null;
        }

        try
        {
            logWriter = new StreamWriter(logPath, append: true, Encoding.UTF8) { AutoFlush = true };
            logChannel.Writer.TryWrite(
                $"# {DateTimeOffset.Now:O} {job.Id} {job.Quality}p proxy={(job.ProxyPort?.ToString() ?? "none")}");
            logChannel.Writer.TryWrite($"# {ytDlp} {string.Join(' ', startInfo.ArgumentList.Select(Quote))}");
            var writer = logWriter;
            logTask = Task.Run(() => WriteLogAsync(logChannel.Reader, writer));
        }
        catch (Exception ex)
        {
            _log.Warn($"Download log could not be created: {ex.Message}");
            logWriter?.Dispose();
            logWriter = null;
        }

        try
        {
            if (!process.Start())
            {
                await FinishLogAsync().ConfigureAwait(false);
                return new AttemptResult(false, false, false, "Не удалось запустить yt-dlp.", 0, TimeSpan.Zero, output, -1);
            }
        }
        catch (Exception ex)
        {
            _log.Error($"yt-dlp start failed for {job.Id}", ex);
            await FinishLogAsync().ConfigureAwait(false);
            return new AttemptResult(
                false,
                false,
                false,
                $"Не удалось запустить yt-dlp: {ex.Message}",
                0,
                TimeSpan.Zero,
                output,
                -1);
        }

        lock (_gate)
        {
            _processes[job.Id] = process;
        }

        var stdoutTask = PumpAsync(job.Id, process.StandardOutput, logChannel.Writer, parseProgress: true);
        // yt-dlp writes the [Merger] line to stdout, but redirecting both streams
        // through the same parser is harmless and catches version differences.
        var stderrTask = PumpAsync(job.Id, process.StandardError, logChannel.Writer, parseProgress: true);

        try
        {
            await process.WaitForExitAsync(_shutdown.Token).ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            KillProcess(process, job.Id);
        }
        catch (Exception ex)
        {
            _log.Warn($"Download wait failed for {job.Id}: {ex.Message}");
        }

        try
        {
            await Task.WhenAll(stdoutTask, stderrTask).ConfigureAwait(false);
        }
        catch
        {
            // output pumping must not change the result
        }

        await FinishLogAsync().ConfigureAwait(false);

        bool canceled;
        lock (_gate)
        {
            _processes.Remove(job.Id);
            canceled = _cancelRequested.Remove(job.Id);
            if (canceled)
            {
                var found = _items.FirstOrDefault(entry => entry.Id == job.Id);
                if (found is not null && found.Status == DownloadItem.StatusDownloading)
                {
                    found.Status = DownloadItem.StatusPaused;
                    found.Speed = "";
                    found.Eta = "";
                    _store.Save(_items);
                }
                else if (found is not null && found.Status == DownloadItem.StatusQueued)
                {
                    // The user pressed "Продолжить" before the killed process was
                    // reaped; the queued job must not be overwritten back to paused.
                    _log.Info($"Download cancel raced with resume: {job.Id} stays queued");
                }
            }
        }

        if (canceled)
        {
            return new AttemptResult(false, true, false, "", 0, TimeSpan.Zero, output, -1);
        }

        started.Stop();
        var exitCode = -1;
        try
        {
            exitCode = process.ExitCode;
        }
        catch
        {
            // process was killed
        }

        if (exitCode == 0 && File.Exists(output))
        {
            var size = new FileInfo(output).Length;
            return new AttemptResult(true, false, false, "", size, started.Elapsed, output, exitCode);
        }

        var reason = ReadLastError(logPath) ?? $"yt-dlp завершился с кодом {exitCode}.";
        var tooLarge = reason.Contains("max-filesize", StringComparison.OrdinalIgnoreCase)
                       || reason.Contains("larger than", StringComparison.OrdinalIgnoreCase)
                       || reason.Contains("too large", StringComparison.OrdinalIgnoreCase);

        // BUG-94: explain the missing-ffmpeg case instead of showing yt-dlp's
        // "Requested format is not available".
        if (!tooLarge && ffmpeg is null && LooksLikeFormatUnavailable(reason))
        {
            reason = job.Quality > 720
                ? $"Для {job.Quality}p нужен ffmpeg. Установите ffmpeg.exe и добавьте его в PATH."
                : "Не нашлось готового файла без склейки. Установите ffmpeg.";
        }

        return new AttemptResult(false, false, tooLarge, Trim(reason, 300), 0, started.Elapsed, output, exitCode);
    }

    private async Task PumpAsync(string id, StreamReader reader, ChannelWriter<string> log, bool parseProgress)
    {
        try
        {
            while (true)
            {
                var line = await reader.ReadLineAsync().ConfigureAwait(false);
                if (line is null)
                {
                    break;
                }

                // Hand the line to the single log writer without awaiting disk I/O.
                log.TryWrite(line);

                if (parseProgress)
                {
                    ParseProgress(id, line);
                }
            }
        }
        catch (Exception ex)
        {
            _log.Warn($"yt-dlp output read failed for {id}: {ex.Message}");
        }
    }

    private static async Task WriteLogAsync(ChannelReader<string> reader, StreamWriter writer)
    {
        try
        {
            while (await reader.WaitToReadAsync().ConfigureAwait(false))
            {
                while (reader.TryRead(out var line))
                {
                    try
                    {
                        await writer.WriteLineAsync(line).ConfigureAwait(false);
                    }
                    catch
                    {
                        // logging is best effort
                    }
                }
            }
        }
        catch
        {
            // logging is best effort
        }
    }

    private void ParseProgress(string id, string line)
    {
        // BUG-72: the merge is a separate phase. Without it the percentage stays
        // at 99% while ffmpeg copies two streams, which looks like a hang.
        if (line.Contains("[Merger]", StringComparison.OrdinalIgnoreCase)
            || line.Contains("Merging formats", StringComparison.OrdinalIgnoreCase))
        {
            var merging = false;
            lock (_gate)
            {
                var item = _items.FirstOrDefault(entry => entry.Id == id);
                if (item is not null
                    && item.Status == DownloadItem.StatusDownloading
                    && !string.Equals(item.Phase, "merging", StringComparison.Ordinal))
                {
                    item.Phase = "merging";
                    item.Percent = 100;
                    item.Speed = "";
                    item.Eta = "";
                    merging = true;
                }
            }

            if (merging)
            {
                Changed?.Invoke();
            }

            return;
        }

        // Two streams are downloaded one after another. "Destination" marks the
        // start of a stream; the second one is audio, and its percentage starts
        // from zero again.
        if (line.Contains("[download] Destination:", StringComparison.OrdinalIgnoreCase)
            || line.Contains("has already been downloaded", StringComparison.OrdinalIgnoreCase))
        {
            var phaseChanged = false;
            lock (_gate)
            {
                var item = _items.FirstOrDefault(entry => entry.Id == id);
                if (item is not null && item.Status == DownloadItem.StatusDownloading)
                {
                    var next = string.IsNullOrEmpty(item.Phase)
                        ? "video"
                        : string.Equals(item.Phase, "video", StringComparison.Ordinal)
                            ? "audio"
                            : item.Phase;
                    if (!string.Equals(item.Phase, next, StringComparison.Ordinal))
                    {
                        item.Phase = next;
                        item.Percent = 0;
                        item.DownloadedBytes = 0;
                        item.TotalBytes = 0;
                        item.Speed = "";
                        item.Eta = "";
                        phaseChanged = true;
                    }
                }
            }

            if (phaseChanged)
            {
                Changed?.Invoke();
            }
        }

        var percentMatch = PercentRegex().Match(line);
        if (!percentMatch.Success)
        {
            return;
        }

        var percent = double.TryParse(
            percentMatch.Groups["pct"].Value,
            NumberStyles.Float,
            CultureInfo.InvariantCulture,
            out var pct)
            ? Math.Clamp(pct, 0, 100)
            : 0;

        var total = ParseSize(percentMatch.Groups["size"].Value, percentMatch.Groups["unit"].Value);
        var speedMatch = SpeedRegex().Match(line);
        var etaMatch = EtaRegex().Match(line);
        var speed = speedMatch.Success ? speedMatch.Value.Trim() : "";
        var eta = etaMatch.Success ? etaMatch.Groups["eta"].Value.Trim() : "";
        if (string.Equals(eta, "Unknown", StringComparison.OrdinalIgnoreCase))
        {
            eta = "";
        }

        lock (_gate)
        {
            var item = _items.FirstOrDefault(entry => entry.Id == id);
            if (item is null || item.Status != DownloadItem.StatusDownloading)
            {
                return;
            }

            // 100% is reserved for the finished file after the merge. Within one
            // stream the bar never goes back; the audio phase starts from zero.
            item.Percent = Math.Min(99, Math.Max(item.Percent, percent));
            item.Speed = NormalizeSpeed(speed);
            item.Eta = eta;
            item.TotalBytes = total;
            if (total > 0)
            {
                item.DownloadedBytes = (long)(total * percent / 100.0);
            }

            var now = DateTime.UtcNow;
            if (now - item.LastNotifyAt < NotifyInterval)
            {
                return;
            }

            item.LastNotifyAt = now;
        }

        Changed?.Invoke();
    }

    private void SetStatus(string id, string status, string error)
    {
        lock (_gate)
        {
            var item = _items.FirstOrDefault(entry => entry.Id == id);
            if (item is null)
            {
                return;
            }

            item.Status = status;
            item.Error = Trim(error, 300);
            item.Speed = "";
            item.Eta = "";
            _store.Save(_items);
        }

        Notify(force: true);
    }

    private void Notify(bool force)
    {
        if (!force)
        {
            return;
        }

        Changed?.Invoke();
    }

    private bool ConsumeCancelIfPending(string id)
    {
        lock (_gate)
        {
            return _cancelRequested.Remove(id);
        }
    }

    private void KillProcess(Process process, string id)
    {
        try
        {
            if (!process.HasExited)
            {
                _log.Info($"Stopping yt-dlp for {id}");
                process.Kill(entireProcessTree: true);
            }
        }
        catch (Exception ex)
        {
            _log.Warn($"yt-dlp stop failed for {id}: {ex.Message}");
        }

        // Wait for the process tree to really exit before Delete/Resume touches
        // the media files or starts another yt-dlp for the same output path.
        try
        {
            if (!process.WaitForExit(5000))
            {
                _log.Warn($"yt-dlp for {id} did not exit within 5 s after kill");
            }
        }
        catch (Exception ex)
        {
            _log.Warn($"yt-dlp exit wait failed for {id}: {ex.Message}");
        }
    }

    private void TryDeleteFiles(DownloadItem? item)
    {
        if (item is null)
        {
            return;
        }

        var directory = Path.GetDirectoryName(item.FilePath);
        if (!IsInsideDownloadsFolder(item.FilePath))
        {
            _log.Warn($"Download file delete refused, path is outside the downloads folder: {item.FilePath}");
            return;
        }

        var siblings = new[]
        {
            item.FilePath,
            Path.ChangeExtension(item.FilePath, ".log"),
            item.FilePath + ".part"
        };

        foreach (var path in siblings)
        {
            DeleteOwnedFile(path);
        }

        // yt-dlp keeps per-stream temp files next to the output (<quality>.f137.mp4
        // etc.). They belong to this download and must not keep the folder alive.
        TryDeleteTemporaryStreams(item);
        TryDeleteEmptyFolder(directory);
    }

    private void TryDeleteTemporaryStreams(DownloadItem item)
    {
        var directory = Path.GetDirectoryName(item.FilePath);
        if (string.IsNullOrEmpty(directory) || !Directory.Exists(directory))
        {
            return;
        }

        var quality = Path.GetFileNameWithoutExtension(item.FilePath);
        var outputName = Path.GetFileName(item.FilePath);
        try
        {
            foreach (var path in Directory.EnumerateFiles(directory, quality + ".*"))
            {
                var name = Path.GetFileName(path);
                if (string.Equals(name, outputName, StringComparison.OrdinalIgnoreCase)
                    || name.EndsWith(".log", StringComparison.OrdinalIgnoreCase))
                {
                    continue;
                }

                if (name.StartsWith(quality + ".f", StringComparison.OrdinalIgnoreCase)
                    || name.StartsWith(quality + ".temp", StringComparison.OrdinalIgnoreCase)
                    || name.EndsWith(".part", StringComparison.OrdinalIgnoreCase)
                    || name.EndsWith(".ytdl", StringComparison.OrdinalIgnoreCase))
                {
                    DeleteOwnedFile(path);
                }
            }
        }
        catch (Exception ex)
        {
            _log.Warn($"Temporary stream cleanup failed for {item.Id}: {ex.Message}");
        }
    }

    /// <summary>Deletes the per-video folder only when it is empty and belongs to us.</summary>
    private void TryDeleteVideoFolder(string videoId)
    {
        var folder = Path.Combine(_store.Folder, videoId);
        if (!IsInsideDownloadsFolder(folder)
            || !string.Equals(Path.GetFileName(folder), videoId, StringComparison.Ordinal))
        {
            _log.Warn($"Download folder delete refused, unexpected path: {folder}");
            return;
        }

        TryDeleteEmptyFolder(folder, recursive: false);
    }

    private bool IsInsideDownloadsFolder(string path)
    {
        try
        {
            var root = Path.GetFullPath(_store.Folder).TrimEnd(Path.DirectorySeparatorChar)
                       + Path.DirectorySeparatorChar;
            var full = Path.GetFullPath(path);
            return full.StartsWith(root, StringComparison.OrdinalIgnoreCase);
        }
        catch
        {
            return false;
        }
    }

    private void DeleteOwnedFile(string path)
    {
        for (var attempt = 0; attempt < 3; attempt++)
        {
            try
            {
                if (File.Exists(path))
                {
                    File.Delete(path);
                }

                return;
            }
            catch (Exception ex) when (attempt < 2)
            {
                // The worker may still be closing the log or releasing the .part
                // just after the killed process exited; retry briefly.
                Thread.Sleep(80);
                _ = ex;
            }
            catch (Exception ex)
            {
                _log.Warn($"Download file delete failed ({Path.GetFileName(path)}): {ex.Message}");
                return;
            }
        }
    }

    private void TryDeleteEmptyFolder(string? directory, bool recursive = false)
    {
        if (string.IsNullOrEmpty(directory) || !IsInsideDownloadsFolder(directory))
        {
            return;
        }

        try
        {
            if (!Directory.Exists(directory))
            {
                return;
            }

            if (recursive || !Directory.EnumerateFileSystemEntries(directory).Any())
            {
                Directory.Delete(directory, recursive: recursive);
                _log.Info($"Download folder deleted: {directory}");
            }
        }
        catch (Exception ex)
        {
            _log.Warn($"Download folder delete failed: {ex.Message}");
        }
    }

    /// <summary>
    /// Deletes .part and temporary stream files of a skipped automatic download.
    /// The merged output is deleted too when a finished file exceeded the limit.
    /// </summary>
    private void TryDeletePartialFiles(DownloadJob job, bool deleteOutput)
    {
        var output = BuildFilePath(job.VideoId, job.Quality);
        if (!IsInsideDownloadsFolder(output))
        {
            return;
        }

        var directory = Path.GetDirectoryName(output);
        if (string.IsNullOrEmpty(directory) || !Directory.Exists(directory))
        {
            return;
        }

        var prefix = Path.GetFileNameWithoutExtension(output) + ".";
        try
        {
            foreach (var path in Directory.EnumerateFiles(directory, prefix + "*"))
            {
                var name = Path.GetFileName(path);
                if (name.EndsWith(".log", StringComparison.OrdinalIgnoreCase))
                {
                    continue;
                }

                if (!deleteOutput
                    && string.Equals(name, Path.GetFileName(output), StringComparison.OrdinalIgnoreCase))
                {
                    continue;
                }

                DeleteOwnedFile(path);
            }

            if (deleteOutput)
            {
                DeleteOwnedFile(output);
            }
        }
        catch (Exception ex)
        {
            _log.Warn($"Partial download cleanup failed for {job.Id}: {ex.Message}");
        }

        TryDeleteEmptyFolder(directory);
    }

    private static bool IsProxy502(string reason) =>
        reason.Contains("502", StringComparison.OrdinalIgnoreCase)
        || reason.Contains("Bad Gateway", StringComparison.OrdinalIgnoreCase);

    private static bool LooksLikeFormatUnavailable(string reason) =>
        reason.Contains("Requested format is not available", StringComparison.OrdinalIgnoreCase)
        || reason.Contains("No video formats found", StringComparison.OrdinalIgnoreCase)
        || reason.Contains("format is not available", StringComparison.OrdinalIgnoreCase)
        || reason.Contains("Only images are available", StringComparison.OrdinalIgnoreCase);

    private static bool NeedsDefaultClients(string reason) =>
        LooksLikeFormatUnavailable(reason)
        || reason.Contains("page needs to be reloaded", StringComparison.OrdinalIgnoreCase);

    /// <summary>
    /// Returns a yt-dlp --js-runtimes value ("deno:path" or "node:path"), or null.
    /// Looked up next to yt-dlp, in the app folder and on PATH.
    /// </summary>
    public static string? FindJavaScriptRuntime(string ytDlpPath)
    {
        var directories = new List<string>();
        try
        {
            var ytDir = Path.GetDirectoryName(ytDlpPath);
            if (!string.IsNullOrEmpty(ytDir))
            {
                directories.Add(ytDir);
                directories.Add(Path.Combine(ytDir, "tools"));
            }
        }
        catch
        {
            // ignore malformed path
        }

        directories.Add(AppContext.BaseDirectory);
        directories.Add(Path.Combine(AppContext.BaseDirectory, "tools"));

        foreach (var name in new[] { "deno.exe", "node.exe" })
        {
            var onPath = ToolLocator.FindOnPath(name);
            if (onPath is not null)
            {
                return $"{Path.GetFileNameWithoutExtension(name)}:{onPath}";
            }

            foreach (var directory in directories)
            {
                try
                {
                    var candidate = Path.Combine(directory, name);
                    if (File.Exists(candidate))
                    {
                        return $"{Path.GetFileNameWithoutExtension(name)}:{Path.GetFullPath(candidate)}";
                    }
                }
                catch
                {
                    // ignore an inaccessible directory
                }
            }
        }

        return null;
    }

    private static bool ShouldSkipMergedFile(DownloadJob job, long bytes) =>
        job.Auto
        && job.MaxSizeMb > 0
        && bytes > (long)job.MaxSizeMb * 1024 * 1024;

    private static string? ReadLastError(string logPath)
    {
        try
        {
            if (!File.Exists(logPath))
            {
                return null;
            }

            var all = File.ReadAllLines(logPath);
            var start = 0;
            for (var index = 0; index < all.Length; index++)
            {
                // Each attempt starts with "# <timestamp> <id> <quality>p ...";
                // only the current attempt may decide the error.
                if (all[index].StartsWith("# ", StringComparison.Ordinal)
                    && all[index].Contains(" proxy=", StringComparison.OrdinalIgnoreCase))
                {
                    start = index + 1;
                }
            }

            var lines = all
                .Skip(start)
                .Where(line => line.Trim().Length > 0 && !line.TrimStart().StartsWith('#'))
                .ToList();

            var tooLarge = lines.LastOrDefault(line =>
                line.Contains("max-filesize", StringComparison.OrdinalIgnoreCase)
                || line.Contains("larger than", StringComparison.OrdinalIgnoreCase));
            if (tooLarge is not null)
            {
                return Trim(tooLarge, 300);
            }

            var error = lines.TakeLast(25).FirstOrDefault(line =>
                line.Contains("ERROR:", StringComparison.OrdinalIgnoreCase)
                || line.Contains("HTTP Error", StringComparison.OrdinalIgnoreCase));
            return error is null ? null : Trim(error, 300);
        }
        catch
        {
            return null;
        }
    }

    private string BuildFilePath(string videoId, int quality)
    {
        return Path.Combine(_store.Folder, videoId, $"{quality}.mp4");
    }

    private static string MakeId(string videoId, int quality) => $"{videoId}_{quality}";

    private static bool IsSafeVideoId(string value) =>
        value.Length is >= 6 and <= 32
        && value.All(c => char.IsLetterOrDigit(c) || c is '-' or '_');

    private static string Trim(string value, int max)
    {
        var text = (value ?? "").Replace("\r", " ").Replace("\n", " ").Trim();
        return text.Length <= max ? text : text[..max];
    }

    private static string Quote(string value) =>
        value.Contains(' ') ? $"\"{value}\"" : value;

    private static long ParseSize(string number, string unit)
    {
        if (!double.TryParse(number, NumberStyles.Float, CultureInfo.InvariantCulture, out var value))
        {
            return 0;
        }

        var multiplier = unit switch
        {
            "KiB" => 1024d,
            "MiB" => 1024d * 1024,
            "GiB" => 1024d * 1024 * 1024,
            _ => 1d
        };
        return (long)(value * multiplier);
    }

    private static string NormalizeSpeed(string raw)
    {
        var match = SpeedRegex().Match(raw);
        if (!match.Success)
        {
            return "";
        }

        var number = match.Groups["speed"].Value;
        var unit = match.Groups["unit"].Value;
        return unit switch
        {
            "KiB" => $"{number} КБ/с",
            "MiB" => $"{number} МБ/с",
            "GiB" => $"{number} ГБ/с",
            _ => $"{number} Б/с"
        };
    }

    public static string FormatBytes(long bytes)
    {
        if (bytes < 1024)
        {
            return $"{bytes} Б";
        }

        if (bytes < 1024 * 1024)
        {
            return $"{bytes / 1024.0:F0} КБ";
        }

        if (bytes < 1024L * 1024 * 1024)
        {
            return $"{bytes / (1024.0 * 1024):F1} МБ";
        }

        return $"{bytes / (1024.0 * 1024 * 1024):F2} ГБ";
    }

    [GeneratedRegex(@"\[download\]\s+(?<pct>\d{1,3}(?:\.\d+)?)%\s+of\s+~?\s*(?<size>[\d.]+)\s*(?<unit>KiB|MiB|GiB|B)", RegexOptions.IgnoreCase)]
    private static partial Regex PercentRegex();

    [GeneratedRegex(@"at\s+(?<speed>[\d.]+)\s*(?<unit>KiB|MiB|GiB|B)/s", RegexOptions.IgnoreCase)]
    private static partial Regex SpeedRegex();

    [GeneratedRegex(@"ETA\s+(?<eta>[\d:]+|Unknown)", RegexOptions.IgnoreCase)]
    private static partial Regex EtaRegex();

    private sealed record DownloadJob(string Id, string VideoId, int Quality, int? ProxyPort, bool Auto = false, int MaxSizeMb = 0);

    private sealed record AttemptResult(
        bool Success,
        bool Canceled,
        bool TooLarge,
        string Reason,
        long Bytes,
        TimeSpan Elapsed,
        string Output,
        int ExitCode);
}
