using System.Globalization;
using System.Windows.Media;
using QRCoder;
using WebFilter.Admin.Converters;

namespace WebFilter.Admin.Tests;

/// <summary>The pairing QR (ANDROID-PLAN §5): drawn from the pairing URI, nothing for blank text.</summary>
public sealed class QrCodeConverterTests
{
    private const string Uri = "webfilter://pair?h=192.168.1.20,10.0.0.5,HUB-PC&p=47800&c=123456";

    [Fact]
    public void Blank_text_gives_no_image()
    {
        var converter = new QrCodeConverter();
        Assert.Null(converter.Convert(null, typeof(ImageSource), null, CultureInfo.InvariantCulture));
        Assert.Null(converter.Convert("  ", typeof(ImageSource), null, CultureInfo.InvariantCulture));
    }

    [Fact]
    public Task The_drawing_is_square_and_matches_the_qr_matrix() => UiThread.RunAsync(() =>
    {
        var image = Assert.IsType<DrawingImage>(new QrCodeConverter().Convert(Uri, typeof(ImageSource), null, CultureInfo.InvariantCulture));
        using var generator = new QRCodeGenerator();
        using var data = generator.CreateQrCode(Uri, QRCodeGenerator.ECCLevel.M);
        var size = data.ModuleMatrix.Count;

        // One unit per module, quiet zone included: the image is exactly the matrix.
        Assert.Equal(size, image.Width, 3);
        Assert.Equal(size, image.Height, 3);
        Assert.True(image.IsFrozen);

        // A finder pattern sits in the top-left corner (after the 4-module quiet zone): dark ring, light ring, dark core.
        var m = data.ModuleMatrix;
        Assert.False(m[0][0]);
        Assert.True(m[4][4]);
        Assert.False(m[5][5]);
        Assert.True(m[7][7]);
        return Task.CompletedTask;
    });
}
