using AssetRipper.Primitives;
using BepInEx;
using Cpp2IL.Core;
using Cpp2IL.Core.Api;
using Cpp2IL.Core.InstructionSets;
using Cpp2IL.Core.OutputFormats;
using Cpp2IL.Core.ProcessingLayers;
using Il2CppInterop.Common;
using Il2CppInterop.Generator;
using Il2CppInterop.Generator.Runners;
using LibCpp2IL;
using Microsoft.Extensions.Logging.Abstractions;

// Match Il2CppInteropManager.ComputeHash for an APK with no installed unity-libs or rename map.
// The launcher loads the installed image, whose final segment differs from the Cpp2IL input.
if (args is ["hash", var image])
{
    using var file = File.OpenRead(image);
    Console.WriteLine(Utility.HashStrings(Utility.HashStream(file),
                                         typeof(InteropAssemblyGenerator).Assembly.GetName().Version.ToString(),
                                         typeof(Cpp2IlApi).Assembly.GetName().Version.ToString()));
    return 0;
}

if (args is not ["generate", var library, var metadata, var unity, var references, var output])
{
    Console.Error.WriteLine("Usage: Generator generate LIBIL2CPP METADATA UNITY_VERSION UNITY_LIBS OUTPUT");
    Console.Error.WriteLine("       Generator hash LIBIL2CPP");
    return 2;
}

if (Directory.Exists(output) && Directory.EnumerateFileSystemEntries(output).Any())
    throw new IOException("Interop output must be empty.");
Directory.CreateDirectory(output);

InstructionSetRegistry.RegisterInstructionSet<NewArmV8InstructionSet>(DefaultInstructionSets.ARM_V8);
LibCpp2IlBinaryRegistry.RegisterBuiltInBinarySupport();
Cpp2IlApi.RuntimeOptions = new Cpp2IlRuntimeArgs();
Cpp2IL.Core.Logging.Logger.WarningLog += (source, message) => Console.Error.WriteLine($"[{source}] {message.Trim()}");
Cpp2IlApi.InitializeLibCpp2Il(library, metadata, UnityVersion.Parse(unity), false);

var layers = new List<Cpp2IlProcessingLayer> { new AttributeInjectorProcessingLayer() };
foreach (var layer in layers) layer.PreProcess(Cpp2IlApi.CurrentAppContext, layers);
foreach (var layer in layers) layer.Process(Cpp2IlApi.CurrentAppContext);

var assemblies = new AsmResolverDllOutputFormatDefault().BuildAssemblies(Cpp2IlApi.CurrentAppContext);
Cpp2IlApi.CurrentAppContext = null;

Il2CppInteropGenerator.Create(new GeneratorOptions
{
    Source = assemblies,
    OutputDir = Path.GetFullPath(output),
    UnityBaseLibsDir = Path.GetFullPath(references),
    NoXrefCache = true,
    Parallel = true
}).AddLogger(NullLogger.Instance).AddInteropAssemblyGenerator().Run();

foreach (var name in new[] { "Assembly-CSharp.dll", "UnityEngine.CoreModule.dll" })
    if (!File.Exists(Path.Combine(output, name))) throw new InvalidDataException($"Missing {name}");

Console.WriteLine($"Generated {Directory.GetFiles(output, "*.dll").Length} interop assemblies for Unity {unity}.");
return 0;
