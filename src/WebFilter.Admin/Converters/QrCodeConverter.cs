using System.Globalization;
using System.Windows;
using System.Windows.Data;
using System.Windows.Media;
using QRCoder;

namespace WebFilter.Admin.Converters;

/// <summary>
/// Turns the pairing URI (<c>webfilter://pair?...</c>) into a QR code drawing the Android agent can scan. QRCoder supplies
/// only the module matrix; the drawing is WPF geometry (black squares on white, with the quiet zone), so it stays sharp at
/// any size and needs no System.Drawing. Null or blank text gives no image.
/// </summary>
public sealed class QrCodeConverter : IValueConverter
{
    public object? Convert(object? value, Type targetType, object? parameter, CultureInfo culture) =>
        value is string text && !string.IsNullOrWhiteSpace(text) ? Draw(text) : null;

    public object ConvertBack(object? value, Type targetType, object? parameter, CultureInfo culture) => throw new NotSupportedException();

    /// <summary>The QR drawing for <paramref name="text"/>; error correction M (survives a slightly blurred camera shot).</summary>
    public static DrawingImage Draw(string text)
    {
        using var generator = new QRCodeGenerator();
        using var data = generator.CreateQrCode(text, QRCodeGenerator.ECCLevel.M);
        var modules = data.ModuleMatrix; // includes the 4-module quiet zone
        var size = modules.Count;

        var dark = new GeometryGroup { FillRule = FillRule.Nonzero };
        for (var y = 0; y < size; y++)
        {
            for (var x = 0; x < size; x++)
            {
                if (modules[y][x])
                {
                    dark.Children.Add(new RectangleGeometry(new Rect(x, y, 1, 1)));
                }
            }
        }

        var drawing = new DrawingGroup();
        drawing.Children.Add(new GeometryDrawing(Brushes.White, null, new RectangleGeometry(new Rect(0, 0, size, size))));
        drawing.Children.Add(new GeometryDrawing(Brushes.Black, null, dark));
        drawing.Freeze();
        var image = new DrawingImage(drawing);
        image.Freeze();
        return image;
    }
}
