/*
 * Copyright 2021-2025, Darchest and contributors.
 * Licensed under the Apache License, Version 2.0
 */

package org.darchest.kastapi.processor

import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.symbol.KSFile
import com.squareup.kotlinpoet.ClassName
import com.squareup.kotlinpoet.CodeBlock
import com.squareup.kotlinpoet.FileSpec
import com.squareup.kotlinpoet.FunSpec
import com.squareup.kotlinpoet.MemberName
import com.squareup.kotlinpoet.buildCodeBlock
import java.io.OutputStreamWriter

class KtorGenerator: KastAPIGenerator() {

    override fun generateFiles(packages: Set<PackageInfo>) {
        val packageName = "org.darchest.kastapi.generated"
        val allSourceFiles = mutableSetOf<KSFile>()
        val usedBaseNames = mutableSetOf<String>()

        data class BundleRef(val fnName: String, val fileName: String)

        val packageBundleFns = mutableMapOf<PackageInfo, List<BundleRef>>()

        for (pkg in packages) {
            val refs = mutableListOf<BundleRef>()
            for (bundle in pkg.bundles) {
                val (fileName, fnName) = allocateBundleNames(bundle, usedBaseNames)
                refs += BundleRef(fnName, fileName)

                val sourceFile = bundle.cls.containingFile!!
                allSourceFiles += sourceFile

                val fileSpecBuilder = FileSpec.builder(packageName, fileName)
                fileSpecBuilder.addImport("io.ktor.server.application", "call")
                collectHttpMethods(bundle).forEach { method ->
                    fileSpecBuilder.addImport("io.ktor.server.routing", method)
                }
                fileSpecBuilder.addFunction(buildBundleFunction(bundle, fnName))

                writeKotlinFile(
                    Dependencies(false, sourceFile),
                    packageName,
                    fileName,
                    fileSpecBuilder.build()
                )
            }
            packageBundleFns[pkg] = refs
        }

        val aggregatorBuilder = FileSpec.builder(packageName, "GeneratedRoutes")
        for (pkg in packages) {
            aggregatorBuilder.addFunction(
                FunSpec.builder("${pkg.name}Routes")
                    .receiver(routeClass)
                    .addCode(buildCodeBlock {
                        for (ref in packageBundleFns[pkg].orEmpty()) {
                            addStatement("%L()", ref.fnName)
                        }
                    })
                    .build()
            )
        }

        writeKotlinFile(
            Dependencies(true, *allSourceFiles.toTypedArray()),
            packageName,
            "GeneratedRoutes",
            aggregatorBuilder.build()
        )
    }

    private fun allocateBundleNames(
        bundle: RoutesBundleInfo,
        usedBaseNames: MutableSet<String>
    ): Pair<String, String> {
        val simpleName = bundle.cls.simpleName.asString()
        var base = simpleName
        var suffix = 1
        while (!usedBaseNames.add(base)) {
            suffix++
            base = "${simpleName}_$suffix"
        }
        val fileName = "${base}Routes"
        val fnName = base.replaceFirstChar { it.lowercaseChar() } + "Routes"
        return fileName to fnName
    }

    private fun writeKotlinFile(
        dependencies: Dependencies,
        packageName: String,
        fileName: String,
        fileSpec: FileSpec
    ) {
        val file = codeGenerator.createNewFile(dependencies, packageName, fileName)
        OutputStreamWriter(file, Charsets.UTF_8).use { writer ->
            fileSpec.writeTo(writer)
        }
    }

    private fun collectHttpMethods(bundle: RoutesBundleInfo): Set<String> {
        val methods = bundle.endpoints.mapNotNull { it.method }.toMutableSet()
        for (child in bundle.children) {
            methods += collectHttpMethods(child)
        }
        return methods
    }

    private fun buildBundleFunction(bundle: RoutesBundleInfo, fnName: String): FunSpec {
        return FunSpec.builder(fnName)
            .receiver(routeClass)
            .addCode(buildCodeBlock {
                add(buildBundleRouteBody(bundle))
            })
            .build()
    }

    private fun buildBundleRouteBody(bundle: RoutesBundleInfo): CodeBlock {
        return buildCodeBlock {
            beginControlFlow("%M(%S)", routeMember, PathParamAliases.rewriteForKtor(bundle.path))
            for (endpoint in bundle.endpoints) {
                add(buildEndpointCode(endpoint, bundle))
            }
            for (child in bundle.children) {
                add(buildBundleRouteBody(child))
            }
            endControlFlowWithProperties(bundle.properties)
        }
    }

    private fun buildEndpointCode(endpoint: EndpointInfo, bundle: RoutesBundleInfo): CodeBlock {
        return buildCodeBlock {
            beginControlFlow("%L(%S)", endpoint.method, PathParamAliases.rewriteForKtor(endpoint.path))

            val args = mutableListOf<String>()
            val localByName = mutableMapOf<String, String>()
            val hasMultipart = endpoint.arguments.any { it.source == ParameterSource.Multipart }
            val allWrappers = resolveWrappers(bundle, endpoint)
            val apiClass = ClassName.bestGuess(bundle.cls.qualifiedName!!.asString())

            if (hasMultipart) {
                require(endpoint.arguments.none { it.source == ParameterSource.Body || it.source == ParameterSource.Form }) {
                    "Multipart endpoints cannot also receive a body or form"
                }
                addStatement("val multipartResources = mutableListOf<%T>()", AutoCloseable::class)
                beginControlFlow("try")
            }

            if (endpoint.arguments.any { it.source == ParameterSource.Form }) {
                addStatement("val form = call.%M()", receiveParametersMember)
            }

            endpoint.arguments.forEachIndexed { ind, arg ->
                if (arg.type == applicationCallFqn) {
                    args += "call"
                    localByName[arg.name] = "call"
                    return@forEachIndexed
                }

                val localName = "arg$ind"
                args += localName
                localByName[arg.name] = localName
                val argType = ClassName.bestGuess(arg.type)

                if (arg.source == ParameterSource.Multipart) {
                    addStatement("var %L: %T? = %L", localName, argType, parameterGetterCode(arg))
                } else {
                    addStatement("val %L = %L", localName, parameterGetterCode(arg))
                }
            }

            val ctorArgs = constructorArguments(bundle, endpoint)
            var nextArgIndex = endpoint.arguments.size
            for (ctorArg in ctorArgs) {
                if (ctorArg.type == applicationCallFqn) {
                    localByName[ctorArg.name] = "call"
                    continue
                }
                if (ctorArg.name in localByName)
                    continue
                val localName = "arg$nextArgIndex"
                nextArgIndex++
                localByName[ctorArg.name] = localName
                addStatement("val %L = %L", localName, parameterGetterCode(ctorArg))
            }
            val ctorCall = ctorArgs.joinToString(", ") { "${it.name} = ${localByName.getValue(it.name)}" }

            if (hasMultipart) {
                add("val api = ")
                if (allWrappers.isEmpty()) beginControlFlow("run")
                for (wrapper in allWrappers) {
                    val wrapperName = wrapper.substringBefore('(')
                    val params = if (wrapper.contains('(') && wrapper.endsWith(')'))
                        wrapper.substringAfter('(').dropLast(1) else ""
                    beginControlFlow("%L(%L).wrap", wrapperName, params)
                }
                addStatement("val instance = %T(%L)", apiClass, ctorCall)
                addStatement("(instance as Any as? %T)?.beforeMultipart(call)", multipartPreflight)
                addStatement("instance")
                repeat(if (allWrappers.isEmpty()) 1 else allWrappers.size) { endControlFlow() }
                addStatement("val multipart = call.%M()", receiveMultipartMember)
                addStatement("var part = multipart.readPart()")
                beginControlFlow("while (part != null)")
                addStatement("val currentPart = part")
                beginControlFlow("try")
                beginControlFlow("when (currentPart.name)")
                endpoint.arguments.forEachIndexed { ind, arg ->
                    if (arg.source != ParameterSource.Multipart)
                        return@forEachIndexed

                    val localName = "arg$ind"
                    val argType = ClassName.bestGuess(arg.type)
                    beginControlFlow("%S ->", arg.name)
                    beginControlFlow("if (%L != null)", localName)
                    addStatement("throw IllegalArgumentException(%S)", "Duplicate multipart parameter '${arg.name}'")
                    endControlFlow()
                    beginControlFlow("val converted = %M(%T.IO)", withContextMember, dispatchers)
                    addStatement(
                        "val value = %T.getMultipartParameter(currentPart, %T::class)",
                        ktorUtility,
                        argType
                    )
                    addStatement("(value as Any? as? %T)?.let { multipartResources.add(it) }", AutoCloseable::class)
                    addStatement("value")
                    endControlFlow()
                    addStatement(
                        "%L = converted",
                        localName
                    )
                    endControlFlow()
                }
                endControlFlow()
                nextControlFlow("finally")
                addStatement("currentPart.dispose()")
                endControlFlow()
                addStatement("part = multipart.readPart()")
                endControlFlow()
            }

            endpoint.arguments.forEachIndexed { ind, arg ->
                if (arg.source != ParameterSource.Multipart || arg.canBeNull)
                    return@forEachIndexed

                val localName = "arg$ind"
                beginControlFlow("if (%L == null)", localName)
                addStatement("throw RuntimeException(%S)", "Missing required form parameter '${arg.name}'")
                endControlFlow()
            }

            val fnCall = args.joinToString(", ")

            if (hasMultipart) {
                if (allWrappers.isEmpty()) {
                    addStatement("val result = api.%L(%L)", endpoint.fnName, fnCall)
                } else {
                    add("val result = ")
                    for (wrapper in allWrappers) {
                        val wrapperName = wrapper.substringBefore('(')
                        val params = if (wrapper.contains('(') && wrapper.endsWith(')'))
                            wrapper.substringAfter('(').dropLast(1) else ""
                        beginControlFlow("%L(%L).wrap", wrapperName, params)
                    }
                    addStatement("api.%L(%L)", endpoint.fnName, fnCall)
                    repeat(allWrappers.size) { endControlFlow() }
                }
            } else if (allWrappers.isEmpty()) {
                addStatement("val api = %T(%L)", apiClass, ctorCall)
                addStatement("val result = api.%L(%L)", endpoint.fnName, fnCall)
            } else {
                add("val result = ")
                for (wrapper in allWrappers) {
                    var wrpName = wrapper
                    var wrpParams: String? = null
                    if (wrpName.contains("(") && wrpName.endsWith(")")) {
                        wrpName = wrapper.substring(0, wrapper.indexOf('('))
                        wrpParams = wrapper.substring(wrapper.indexOf('(') + 1, wrapper.length - 1)
                    }
                    if (wrpParams != null) {
                        beginControlFlow("%L(%L).wrap", wrpName, wrpParams)
                    } else {
                        beginControlFlow("%L().wrap", wrpName)
                    }
                }
                addStatement("val api = %T(%L)", apiClass, ctorCall)
                addStatement("api.%L(%L)", endpoint.fnName, fnCall)
                repeat(allWrappers.size) {
                    endControlFlow()
                }
            }

            val returnType = ClassName.bestGuess(endpoint.returnType)
            if (endpoint.pairWithCode) {
                addStatement(
                    "%T.respond(call, result.first, result.second, %T::class)",
                    ktorUtility,
                    returnType
                )
            } else {
                addStatement(
                    "%T.respond(call, %L, result, %T::class)",
                    ktorUtility,
                    endpoint.codeOnSuccess ?: 200,
                    returnType
                )
            }

            if (hasMultipart) {
                nextControlFlow("finally")
                addStatement("multipartResources.asReversed().forEach { resource -> runCatching { resource.close() }.onFailure { call.application.environment.log.warn(%S, it) } }", "Failed to clean up multipart resource")
                endControlFlow()
            }

            val codePath = "${apiClass.canonicalName}#${endpoint.fnName}"
            endControlFlowWithProperties(endpoint.properties + ("codePath" to codePath))
        }
    }

    private fun CodeBlock.Builder.endControlFlowWithProperties(properties: List<Pair<String, String>>) {
        if (properties.isEmpty()) {
            endControlFlow()
            return
        }
        unindent()
        add("}")
        for ((key, value) in properties) {
            add(".%M(%S, %S)", setKastApiPropertyMember, key, value)
        }
        add("\n")
    }

    private fun parameterGetterCode(arg: ArgumentInfo): CodeBlock {
        val argType = ClassName.bestGuess(arg.type)
        return when (arg.source) {
            ParameterSource.Path -> {
                val fnName = if (arg.canBeNull) "getOptionalPathParameter" else "getRequiredPathParameter"
                CodeBlock.of("%T.%L(call, %S, %T::class)", ktorUtility, fnName, arg.name, argType)
            }
            ParameterSource.Query -> {
                val fnName = if (arg.canBeNull) "getOptionalQueryParameter" else "getRequiredQueryParameter"
                CodeBlock.of("%T.%L(call, %S, %T::class)", ktorUtility, fnName, arg.name, argType)
            }
            ParameterSource.Body -> {
                CodeBlock.of("call.%M<%T>()", receiveMember, argType)
            }
            ParameterSource.Form -> {
                val fnName = if (arg.canBeNull) "getOptionalFormParameter" else "getRequiredFormParameter"
                CodeBlock.of("%T.%L(form, %S, %T::class)", ktorUtility, fnName, arg.name, argType)
            }
            ParameterSource.Multipart -> {
                CodeBlock.of("null")
            }
        }
    }

    private fun resolveWrappers(bundle: RoutesBundleInfo, endpoint: EndpointInfo): List<String> {
        val allWrappers = mutableListOf<String>()
        val globalWrappers = KastApiProcessor.collectIndexedValues(options, "org.darchest.kastapi.defaultWrappers")
        allWrappers.addAll(globalWrappers)

        fun wrapperKey(it: String) = if (it.contains('(')) it.substring(0, it.indexOf('(')) else it

        for (ancestor in bundle.ancestorChain()) {
            allWrappers.addAll(ancestor.wrappers.distinct())
            allWrappers.removeAll { ancestor.removedWrappers.contains(wrapperKey(it)) }
        }

        allWrappers.addAll(endpoint.wrappers.distinct())
        allWrappers.removeAll { endpoint.removedWrappers.contains(wrapperKey(it)) }

        if (endpoint.removeAllWrappers)
            allWrappers.clear()

        return allWrappers
    }

    companion object {
        private val routeClass = ClassName("io.ktor.server.routing", "Route")
        private val ktorUtility = ClassName("org.darchest.kastapi.ktor.utility", "KtorUtility")
        private val multipartPreflight = ClassName("org.darchest.kastapi.ktor.utility", "MultipartPreflight")
        private val dispatchers = ClassName("kotlinx.coroutines", "Dispatchers")
        private val withContextMember = MemberName("kotlinx.coroutines", "withContext")

        private val routeMember = MemberName("io.ktor.server.routing", "route")
        private val setKastApiPropertyMember = MemberName("org.darchest.kastapi.ktor.utility", "setKastApiProperty")
        private val receiveMember = MemberName("io.ktor.server.request", "receive")
        private val receiveParametersMember = MemberName("io.ktor.server.request", "receiveParameters")
        private val receiveMultipartMember = MemberName("io.ktor.server.request", "receiveMultipart")
    }
}
