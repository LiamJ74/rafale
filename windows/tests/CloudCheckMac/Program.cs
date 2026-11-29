using System;
using System.IO;
using System.Text.Json;
using System.Text.Json.Serialization;
using System.Threading;
using Rafale;

if (args.Length > 0 && args[0] == "--tests") return await Tests.Run();

var s = JsonSerializer.Deserialize<CloudStorage>(File.ReadAllText(args[0]), new JsonSerializerOptions { Converters = { new JsonStringEnumConverter() } })!;
var secret = Environment.GetEnvironmentVariable("RAFALE_SECRET") ?? "";
Console.WriteLine($"{s.KindTitle} — test de connexion : " + (await Cloud.Test(s, secret) ?? "OK"));
if (args.Length < 2) return 0;
var b = Backends.For(s, secret);
var size = new FileInfo(args[1]).Length;
var key = s.Key(Path.GetFileName(args[1]));
long seen = 0;
var t = System.Diagnostics.Stopwatch.StartNew();
await b.Upload(args[1], size, key, n => seen = n, CancellationToken.None);
Console.WriteLine($"envoyé {key} : {size} octets, progression {seen}, {t.Elapsed.TotalSeconds:0.0} s{(s.Kind == StorageKind.S3 && size > Cloud.MultipartThreshold ? " (multipart)" : "")}");
Console.WriteLine("lien : " + b.Link(key));
if (args.Length > 2 && args[2] == "delete") { await b.Delete(key); Console.WriteLine("supprimé"); }
return 0;
