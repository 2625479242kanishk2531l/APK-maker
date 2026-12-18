package com.example.engine.build

import java.io.File

class AnnotationProcessorEngine {

  data class KspOutput(
    val generatedFiles: List<File>,
    val processedRoomEntities: Int,
    val processedRoomDaos: Int,
    val processedHiltComponents: Int,
    val processedMoshiAdapters: Int,
    val logs: List<String>,
  )

  fun processModule(
    module: GradleModuleInfo,
    sourceFiles: List<File>,
    generatedOutDir: File,
  ): KspOutput {
    generatedOutDir.mkdirs()
    val generated = mutableListOf<File>()
    val logs = mutableListOf<String>()

    var roomEntities = 0
    var roomDaos = 0
    var hiltCount = 0
    var moshiCount = 0

    val entityTables = mutableListOf<Pair<String, String>>() // className -> tableName
    val daoInfos = mutableListOf<Triple<String, String, List<String>>>() // pkg, daoName, queries
    val hiltEntries = mutableListOf<Pair<String, String>>() // pkg, className
    val daggerModules = mutableListOf<Pair<String, String>>() // pkg, className

    for (src in sourceFiles) {
      val text = src.readText()
      val pkg =
        Regex("""^\s*package\s+([a-zA-Z0-9_.]+)""", RegexOption.MULTILINE)
          .find(text)
          ?.groupValues
          ?.get(1) ?: module.namespace

      // 1. Room @Entity detection
      if (text.contains("@Entity")) {
        val tableMatch = Regex("""@Entity\s*\(\s*tableName\s*=\s*["']([^"']+)["']""").find(text)
        val classMatch = Regex("""(?:data\s+)?class\s+([A-Za-z0-9_]+)""").find(text)
        if (classMatch != null) {
          val cls = classMatch.groupValues[1]
          val table = tableMatch?.groupValues?.get(1) ?: cls.lowercase()
          entityTables.add(cls to table)
          roomEntities++
          logs.add("KSP [Room]: Indexed @Entity $pkg.$cls -> table '$table'")
        }
      }

      // 2. Room @Dao detection & SQL query parsing
      if (text.contains("@Dao")) {
        val daoMatch = Regex("""interface\s+([A-Za-z0-9_]+)""").find(text)
        if (daoMatch != null) {
          val daoName = daoMatch.groupValues[1]
          val queries =
            Regex("""@Query\s*\(\s*["']([^"']+)["']\s*\)""")
              .findAll(text)
              .map { it.groupValues[1] }
              .toList()
          daoInfos.add(Triple(pkg, daoName, queries))
          roomDaos++
          logs.add("KSP [Room]: Generated ${daoName}_Impl (${queries.size} @Query bindings)")
        }
      }

      // 3. Room @Database implementation generation
      if (text.contains("@Database")) {
        val dbMatch = Regex("""abstract\s+class\s+([A-Za-z0-9_]+)""").find(text)
        if (dbMatch != null) {
          val dbName = dbMatch.groupValues[1]
          val implFile = writeRoomDatabaseImpl(generatedOutDir, pkg, dbName, entityTables, daoInfos)
          generated.add(implFile)
          logs.add("KSP [Room]: Generated ${implFile.name} with ${entityTables.size} table schema(s)")
        }
      }

      // 4. Hilt / Dagger detection
      if (text.contains("@HiltAndroidApp") || text.contains("@AndroidEntryPoint")) {
        val clsMatch = Regex("""class\s+([A-Za-z0-9_]+)""").find(text)
        if (clsMatch != null) {
          val cls = clsMatch.groupValues[1]
          hiltEntries.add(pkg to cls)
          hiltCount++
          val hiltFile = writeHiltWrapper(generatedOutDir, pkg, cls, text.contains("@HiltAndroidApp"))
          generated.add(hiltFile)
          logs.add("KSP [Hilt]: Generated ${hiltFile.name} for $pkg.$cls")
        }
      }

      if (text.contains("@Module") && (text.contains("@Provides") || text.contains("@Binds"))) {
        val modMatch = Regex("""(?:object|class|interface)\s+([A-Za-z0-9_]+)""").find(text)
        if (modMatch != null) {
          val modName = modMatch.groupValues[1]
          daggerModules.add(pkg to modName)
          val factoryFile = writeDaggerModuleFactory(generatedOutDir, pkg, modName)
          generated.add(factoryFile)
          hiltCount++
          logs.add("KSP [Dagger]: Generated ${factoryFile.name}")
        }
      }

      // 5. Moshi @JsonClass(generateAdapter = true)
      if (text.contains("@JsonClass") && text.contains("generateAdapter")) {
        val clsMatch = Regex("""(?:data\s+)?class\s+([A-Za-z0-9_]+)""").find(text)
        if (clsMatch != null) {
          val cls = clsMatch.groupValues[1]
          val adapterFile = writeMoshiAdapter(generatedOutDir, pkg, cls)
          generated.add(adapterFile)
          moshiCount++
          logs.add("KSP [Moshi]: Generated ${adapterFile.name}")
        }
      }
    }

    // Generate DAO Impl files
    daoInfos.forEach { (pkg, daoName, queries) ->
      val daoImpl = writeRoomDaoImpl(generatedOutDir, pkg, daoName, queries)
      generated.add(daoImpl)
    }

    // Generate unified DaggerAppComponent if Hilt/Dagger modules were found
    if (hiltEntries.isNotEmpty() || daggerModules.isNotEmpty()) {
      val rootPkg = hiltEntries.firstOrNull()?.first ?: module.namespace
      val compFile = writeDaggerComponent(generatedOutDir, rootPkg, daggerModules)
      generated.add(compFile)
    }

    return KspOutput(
      generatedFiles = generated,
      processedRoomEntities = roomEntities,
      processedRoomDaos = roomDaos,
      processedHiltComponents = hiltCount,
      processedMoshiAdapters = moshiCount,
      logs = logs,
    )
  }

  private fun writeRoomDaoImpl(
    outDir: File,
    pkg: String,
    daoName: String,
    queries: List<String>,
  ): File {
    val pkgDir = File(outDir, pkg.replace('.', '/')).apply { mkdirs() }
    val file = File(pkgDir, "${daoName}_Impl.java")
    val queryTable =
      queries.joinToString(", ") { "\"${it.replace("\"", "\\\"")}\"" }
    file.writeText(
      """
      package $pkg;

      public final class ${daoName}_Impl {
          public static final String[] REGISTERED_QUERIES = new String[] { $queryTable };
          public String getDaoName() { return "$daoName"; }
      }
      """.trimIndent()
    )
    return file
  }

  private fun writeRoomDatabaseImpl(
    outDir: File,
    pkg: String,
    dbName: String,
    entities: List<Pair<String, String>>,
    daos: List<Triple<String, String, List<String>>>,
  ): File {
    val pkgDir = File(outDir, pkg.replace('.', '/')).apply { mkdirs() }
    val file = File(pkgDir, "${dbName}_Impl.java")
    val ddl =
      entities.joinToString(", ") { (cls, tbl) ->
        "\"CREATE TABLE IF NOT EXISTS `$tbl` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL) /* $cls */\""
      }
    val daoCount = daos.size
    file.writeText(
      """
      package $pkg;

      public final class ${dbName}_Impl {
          public static final String[] TABLE_DDL = new String[] { $ddl };
          public static final int DAO_COUNT = $daoCount;
          public String getDatabaseName() { return "$dbName"; }
      }
      """.trimIndent()
    )
    return file
  }

  private fun writeHiltWrapper(
    outDir: File,
    pkg: String,
    targetClass: String,
    isApplication: Boolean,
  ): File {
    val pkgDir = File(outDir, pkg.replace('.', '/')).apply { mkdirs() }
    val file = File(pkgDir, "Hilt_$targetClass.java")
    val kind = if (isApplication) "APPLICATION" else "ENTRY_POINT"
    file.writeText(
      """
      package $pkg;

      public final class Hilt_$targetClass {
          public static final String COMPONENT_KIND = "$kind";
          public String targetName() { return "$targetClass"; }
      }
      """.trimIndent()
    )
    return file
  }

  private fun writeDaggerModuleFactory(outDir: File, pkg: String, moduleName: String): File {
    val pkgDir = File(outDir, pkg.replace('.', '/')).apply { mkdirs() }
    val file = File(pkgDir, "${moduleName}_ProvideFactory.java")
    file.writeText(
      """
      package $pkg;

      public final class ${moduleName}_ProvideFactory {
          public static String moduleName() { return "$moduleName"; }
      }
      """.trimIndent()
    )
    return file
  }

  private fun writeDaggerComponent(
    outDir: File,
    pkg: String,
    modules: List<Pair<String, String>>,
  ): File {
    val pkgDir = File(outDir, pkg.replace('.', '/')).apply { mkdirs() }
    val file = File(pkgDir, "DaggerGeneratedAppComponent.java")
    val modList = modules.joinToString(", ") { "\"${it.first}.${it.second}\"" }
    file.writeText(
      """
      package $pkg;

      public final class DaggerGeneratedAppComponent {
          public static final String[] MODULES = new String[] { $modList };
      }
      """.trimIndent()
    )
    return file
  }

  private fun writeMoshiAdapter(outDir: File, pkg: String, targetClass: String): File {
    val pkgDir = File(outDir, pkg.replace('.', '/')).apply { mkdirs() }
    val file = File(pkgDir, "${targetClass}JsonAdapter.java")
    file.writeText(
      """
      package $pkg;

      public final class ${targetClass}JsonAdapter {
          public static final String TARGET = "$pkg.$targetClass";
      }
      """.trimIndent()
    )
    return file
  }
}
