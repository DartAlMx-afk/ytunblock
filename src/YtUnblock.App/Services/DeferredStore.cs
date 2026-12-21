using System.Text.Json;
using YtUnblock.App.Models;

namespace YtUnblock.App.Services;

/// <summary>
/// Local queue of deferred videos. The file is written atomically (temp + replace)
/// and a corrupt file is moved aside to deferred.json.bak instead of blocking startup.
/// </summary>
public sealed class DeferredStore
{
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        WriteIndented = true,
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true,
        ReadCommentHandling = JsonCommentHandling.Skip,
        AllowTrailingCommas = true
    };

    private readonly AppLogger _log;
    private readonly object _gate = new();
    private readonly List<DeferredVideo> _items = [];

    public DeferredStore(AppLogger log)
    {
        _log = log;
        FilePath = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "YtUnblock",
            "deferred.json");
        Load();
    }

    public string FilePath { get; }

    public int Count
    {
        get
        {
            lock (_gate)
            {
                return _items.Count;
            }
        }
    }

    public IReadOnlyList<DeferredVideo> Snapshot()
    {
        lock (_gate)
        {
            return _items
                .Select(Clone)
                .ToList();
        }
    }

    public bool Contains(string videoId)
    {
        lock (_gate)
        {
            return _items.Any(item => SameId(item.VideoId, videoId));
        }
    }

    /// <summary>
    /// Adds a video or refreshes the metadata of an existing entry. The entry keeps
    /// its progress and original added time when only the title/channel changed.
    /// </summary>
    public DeferredVideo Add(DeferredVideo incoming)
    {
        lock (_gate)
        {
            var existing = _items.FirstOrDefault(item => SameId(item.VideoId, incoming.VideoId));
            if (existing is not null)
            {
                existing.Title = incoming.Title;
                existing.Channel = incoming.Channel;
                existing.ThumbnailUrl = incoming.ThumbnailUrl;
                if (incoming.DurationSec > 0)
                {
                    existing.DurationSec = incoming.DurationSec;
                }

                SaveLocked();
                return Clone(existing);
            }

            var item = Clone(incoming);
            item.AddedAt = DateTimeOffset.UtcNow;
            _items.Insert(0, item);
            SaveLocked();
            return Clone(item);
        }
    }

    /// <summary>Used by the "Вернуть" action; keeps the progress the entry had.</summary>
    public void Restore(DeferredVideo incoming)
    {
        lock (_gate)
        {
            if (_items.Any(item => SameId(item.VideoId, incoming.VideoId)))
            {
                return;
            }

            var item = Clone(incoming);
            _items.Insert(0, item);
            SaveLocked();
        }
    }

    public bool Remove(string videoId)
    {
        lock (_gate)
        {
            var item = _items.FirstOrDefault(entry => SameId(entry.VideoId, videoId));
            if (item is null)
            {
                return false;
            }

            _items.Remove(item);
            SaveLocked();
            return true;
        }
    }

    /// <summary>
    /// Stores playback progress. Returns true when the entry was auto-removed for
    /// reaching 90% of its duration; <paramref name="removed"/> is the snapshot the
    /// page can offer to restore.
    /// </summary>
    public bool RecordProgress(
        string videoId,
        double positionSec,
        double watchedSec,
        double durationSec,
        out DeferredVideo? removed)
    {
        removed = null;
        lock (_gate)
        {
            var item = _items.FirstOrDefault(entry => SameId(entry.VideoId, videoId));
            if (item is null)
            {
                return false;
            }

            if (durationSec > 0)
            {
                item.DurationSec = durationSec;
            }

            var position = Math.Max(0, positionSec);
            item.LastPositionSec = position;
            item.WatchedSec = Math.Max(item.WatchedSec, Math.Max(0, watchedSec));

            if (item.DurationSec > 0 && item.WatchedSec >= item.DurationSec * 0.9)
            {
                removed = Clone(item);
                _items.Remove(item);
                SaveLocked();
                _log.Info($"Deferred video finished and removed: {item.VideoId}");
                return true;
            }

            SaveLocked();
            return false;
        }
    }

    public void Flush()
    {
        lock (_gate)
        {
            SaveLocked();
        }
    }

    private void Load()
    {
        try
        {
            if (!File.Exists(FilePath))
            {
                return;
            }

            var json = File.ReadAllText(FilePath);
            var parsed = JsonSerializer.Deserialize<List<DeferredVideo>>(json, JsonOptions);
            if (parsed is null)
            {
                throw new InvalidOperationException("deferred.json deserialized to null");
            }

            foreach (var item in parsed)
            {
                if (item is null)
                {
                    continue;
                }

                if (string.IsNullOrWhiteSpace(item.VideoId) || item.VideoId.Length > 32)
                {
                    continue;
                }

                item.Title = item.Title ?? "";
                item.Channel = item.Channel ?? "";
                item.ThumbnailUrl = item.ThumbnailUrl ?? "";
                item.DurationSec = double.IsFinite(item.DurationSec) ? Math.Max(0, item.DurationSec) : 0;
                item.LastPositionSec = double.IsFinite(item.LastPositionSec) ? Math.Max(0, item.LastPositionSec) : 0;
                item.WatchedSec = double.IsFinite(item.WatchedSec) ? Math.Max(0, item.WatchedSec) : 0;
                _items.Add(item);
            }

            _log.Info($"Deferred list loaded: {_items.Count} item(s) from {FilePath}");
        }
        catch (Exception ex)
        {
            _log.Error("Failed to read deferred.json, starting with an empty queue", ex);
            TryMoveBrokenFile();
            _items.Clear();
            SaveLocked();
        }
    }

    private void TryMoveBrokenFile()
    {
        try
        {
            var backup = FilePath + ".bak";
            File.Move(FilePath, backup, overwrite: true);
            _log.Warn($"Broken deferred.json moved to {backup}");
        }
        catch (Exception ex)
        {
            _log.Warn($"Could not move broken deferred.json: {ex.Message}");
        }
    }

    private void SaveLocked()
    {
        try
        {
            var directory = Path.GetDirectoryName(FilePath);
            if (!string.IsNullOrEmpty(directory))
            {
                Directory.CreateDirectory(directory);
            }

            var temp = FilePath + ".tmp";
            var json = JsonSerializer.Serialize(_items, JsonOptions);
            File.WriteAllText(temp, json);
            File.Move(temp, FilePath, overwrite: true);
        }
        catch (Exception ex)
        {
            _log.Error("Failed to save deferred.json", ex);
        }
    }

    private static bool SameId(string left, string right) =>
        string.Equals(left, right, StringComparison.Ordinal);

    private static DeferredVideo Clone(DeferredVideo source) => new()
    {
        VideoId = source.VideoId,
        Title = source.Title,
        Channel = source.Channel,
        ThumbnailUrl = source.ThumbnailUrl,
        DurationSec = source.DurationSec,
        AddedAt = source.AddedAt,
        LastPositionSec = source.LastPositionSec,
        WatchedSec = source.WatchedSec
    };
}
