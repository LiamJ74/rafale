// Remplaçants minimaux des types WPF/app utilisés par Cloud.cs (le vrai code est dans src/).
using System;
using System.IO;
using System.Text.RegularExpressions;
namespace Rafale;
public enum Category { Video, Music, Document, Archive, App, Image, Other }
public static class Categories { public static Category Of(string n) => Category.Other; }
static class Store
{
    public static readonly string Support = Directory.CreateDirectory(Path.Combine(Path.GetTempPath(), "rafale-cloudcheck")).FullName;
    public static readonly string BufferRoot = Path.Combine(Support, "Tampon");
}
static class Program { public static void Notify(string t, string b) => Console.WriteLine($"[notif] {t} : {b}"); }
static class L10n
{
    public static string T(string k, params object[] a) { int i = 0; return Regex.Replace(k, "%@|%lld", _ => i < a.Length ? $"{a[i++]}" : ""); }
}
public sealed class Finished { public string Name = "", Path = ""; }
static class Fmt { public static string Bytes(long b) => $"{b} o"; }
