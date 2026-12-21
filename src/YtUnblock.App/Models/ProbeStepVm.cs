using System.ComponentModel;
using System.Runtime.CompilerServices;
using YtUnblock.App.Services;
using Brush = System.Windows.Media.Brush;
using Color = System.Windows.Media.Color;
using ColorConverter = System.Windows.Media.ColorConverter;
using SolidColorBrush = System.Windows.Media.SolidColorBrush;

namespace YtUnblock.App.Models;

public sealed class ProbeStepVm : INotifyPropertyChanged
{
    private static readonly Brush PendingBrush = Freeze("#8A8A8A");
    private static readonly Brush RunningBrush = Freeze("#C9A227");
    private static readonly Brush OkBrush = Freeze("#5FA97C");
    private static readonly Brush FailedBrush = Freeze("#C96A6A");
    private static readonly Brush SkippedBrush = Freeze("#6B6B6B");

    private string _stateText = "Ожидает";
    private string _speedText = "";
    private Brush _dotBrush = PendingBrush;
    private Brush _stateBrush = PendingBrush;

    public ProbeStepVm(string name)
    {
        Name = name;
    }

    public string Name { get; }

    public string StateText
    {
        get => _stateText;
        private set => SetField(ref _stateText, value);
    }

    public string SpeedText
    {
        get => _speedText;
        private set => SetField(ref _speedText, value);
    }

    public Brush DotBrush
    {
        get => _dotBrush;
        private set => SetField(ref _dotBrush, value);
    }

    public Brush StateBrush
    {
        get => _stateBrush;
        private set => SetField(ref _stateBrush, value);
    }

    public event PropertyChangedEventHandler? PropertyChanged;

    public void Apply(
        ProbeStepState state,
        string? detail = null,
        int? latencyMs = null,
        double? speedMBps = null,
        int? successes = null)
    {
        SpeedText = speedMBps is > 0 ? $"{speedMBps:0.0} МБ/с" : "";

        switch (state)
        {
            case ProbeStepState.Running:
                StateText = "Проверяю";
                DotBrush = RunningBrush;
                StateBrush = RunningBrush;
                break;

            case ProbeStepState.Ok:
                StateText = successes is not null ? $"{successes}/3" : "Работает";
                DotBrush = OkBrush;
                StateBrush = OkBrush;
                break;

            case ProbeStepState.Failed:
                StateText = string.IsNullOrWhiteSpace(detail) ? "Не подошла" : detail;
                DotBrush = FailedBrush;
                StateBrush = FailedBrush;
                break;

            case ProbeStepState.Skipped:
                StateText = "Пропущена";
                DotBrush = SkippedBrush;
                StateBrush = SkippedBrush;
                break;

            default:
                StateText = "Ожидает";
                DotBrush = PendingBrush;
                StateBrush = PendingBrush;
                break;
        }
    }

    private static Brush Freeze(string hex)
    {
        var brush = new SolidColorBrush((Color)ColorConverter.ConvertFromString(hex));
        brush.Freeze();
        return brush;
    }

    private void SetField<T>(ref T field, T value, [CallerMemberName] string? propertyName = null)
    {
        if (EqualityComparer<T>.Default.Equals(field, value))
        {
            return;
        }

        field = value;
        PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(propertyName));
    }
}
