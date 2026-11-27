/*
 * Copyright 2021-2025, Darchest and contributors.
 * Licensed under the Apache License, Version 2.0
 */

package org.darchest.kastapi.processor

import com.google.devtools.ksp.KspExperimental
import com.google.devtools.ksp.getDeclaredFunctions
import com.google.devtools.ksp.isAnnotationPresent
import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.symbol.*
import org.darchest.kastapi.annotations.*
import kotlin.reflect.KClass

class PackageInfo(
    val name: String
) {
    val bundles = mutableListOf<RoutesBundleInfo>()
}

class RoutesBundleInfo(
    val cls: KSClassDeclaration,
    val path: String
) {
    var parent: RoutesBundleInfo? = null
    val children = mutableListOf<RoutesBundleInfo>()
    val wrappers = mutableListOf<String>()
    val removedWrappers = mutableListOf<String>()
    val tags = mutableListOf<String>()
    val properties = mutableListOf<Pair<String, String>>()
    val endpoints = mutableListOf<EndpointInfo>()

    fun pathChain(): List<String> = (parent?.pathChain().orEmpty()) + path

    fun fullPath(): String =
        pathChain().filter { it.isNotEmpty() }.joinToString("/") { it.trim('/') }

    fun tagsChain(): List<String> = (parent?.tagsChain().orEmpty()) + tags

    fun ancestorChain(): List<RoutesBundleInfo> =
        generateSequence(this) { it.parent }.toList().asReversed()
}

class EndpointInfo(
    val method: String?,
    val fnName: String,
    val path: String,
) {
    val arguments = mutableListOf<ArgumentInfo>()
    var codeOnSuccess: Int? = null
    val wrappers = mutableListOf<String>()
    val removedWrappers = mutableListOf<String>()
    val tags = mutableListOf<String>()
    val properties = mutableListOf<Pair<String, String>>()
    var removeAllWrappers = false
    var pairWithCode: Boolean = false
    var fileResult: Boolean = false
    var returnType: String = "Unit"
}

class ArgumentInfo(
    val name: String,
    val type: String,
    val canBeNull: Boolean,
    val source: ParameterSource,
    var openApiName: String = name,
)

enum class ParameterSource {
    Path,
    Query,
    Body,
    Form,
    Multipart,
}

class KastApiProcessor(
    private val codeGenerator: CodeGenerator,
    private val logger: KSPLogger,
    private val options: Map<String, String>
): SymbolProcessor {

    override fun process(resolver: Resolver): List<KSAnnotated> {
        val routes = resolver.getSymbolsWithAnnotation(Routes::class.qualifiedName!!)
            .filterIsInstance<KSClassDeclaration>()

        if (routes.none()) return emptyList()

        val packages = mutableMapOf<String, PackageInfo>()
        val allBundles = mutableListOf<RoutesBundleInfo>()
        val byCls = mutableMapOf<KSClassDeclaration, RoutesBundleInfo>()

        for (routeCls in routes) {
            val bundlePath = getRouteBundlePath(routeCls)
            val bundle = RoutesBundleInfo(routeCls, bundlePath)

            bundle.wrappers.addAll(getAddWrappersList(routeCls))
            bundle.removedWrappers.addAll(getRemoveWrappersList(routeCls))
            bundle.tags.addAll(getTagsList(routeCls))
            bundle.properties.addAll(getAddProperties(routeCls))

            byCls[routeCls] = bundle
            allBundles += bundle
            fillEndpoints(bundle, resolver)
        }

        for (bundle in allBundles) {
            val parentDecl = bundle.cls.parentDeclaration as? KSClassDeclaration ?: continue
            val parent = byCls[parentDecl] ?: continue
            bundle.parent = parent
            parent.children += bundle
        }

        for (bundle in allBundles) {
            if (bundle.parent != null) continue
            val packageName = getPackageName(bundle.cls)
            packages.getOrPut(packageName) { PackageInfo(packageName) }.bundles += bundle
        }

        for (bundle in allBundles) {
            resolvePathAliases(bundle)
        }

        val generators = collectIndexedValues(options, "org.darchest.kastapi.generators")
            .ifEmpty { listOf(
                "org.darchest.kastapi.processor.KtorGenerator",
                "org.darchest.kastapi.processor.OpenAPIGenerator",
        ) }

        for (generatorName in generators) {
            val cls = Class.forName(generatorName).kotlin
            val generator = cls.constructors.first().call() as KastAPIGenerator
            generator.init(resolver, codeGenerator, logger, options)
            generator.generateFiles(packages.values.toSet())
        }

        return emptyList()
    }

    private fun fillEndpoints(bundle: RoutesBundleInfo, resolver: Resolver) {
        for ((route, declarations) in collectEndpointFunctions(bundle.cls)) {
            val (httpMethod, path) = route
            val fn = declarations.first()

            val endpointInfo = EndpointInfo(
                httpMethod,
                fn.simpleName.asString(),
                path
            )
            bundle.endpoints += endpointInfo

            var returnType = fn.returnType?.resolve()
            if (returnType != null && returnType.declaration.qualifiedName?.asString() == "kotlin.Pair") {
                endpointInfo.pairWithCode = returnType.arguments[0].type?.resolve()?.declaration?.qualifiedName?.asString() == "kotlin.Int"
                returnType = returnType.arguments[1].type?.resolve()
            }

            if (returnType != null && returnType.declaration.qualifiedName?.asString() == "org.darchest.kastapi.ktor.utility.InMemoryFile") {
                endpointInfo.fileResult = true
            }
            endpointInfo.returnType = returnType?.declaration?.qualifiedName?.asString() ?: "Unit"

            val codeAnno = fn.annotations.find { it.shortName.asString() == "CodeOnSuccess" }
            if (codeAnno != null)
                endpointInfo.codeOnSuccess = codeAnno.arguments[0].value as Int

            endpointInfo.wrappers.addAll(getAddWrappersList(fn))
            endpointInfo.removedWrappers.addAll(getRemoveWrappersList(fn))
            endpointInfo.tags.addAll(getTagsList(fn))
            // An annotated override can supply its own properties and inherit others from the same method.
            val properties = mutableMapOf<String, String>()
            for (declaration in declarations.asReversed()) {
                if (declaration == fn || resolver.overrides(fn, declaration)) {
                    properties.putAll(getAddProperties(declaration))
                }
            }
            endpointInfo.properties += properties.toList()
            endpointInfo.removeAllWrappers = hasRemoveAllWrappers(fn)

            for (param in fn.parameters) {
                val source = detectParameterSourceByAnnotation(param)
                val type = param.type.resolve()
                val paramName = param.name!!.asString()
                val arg = ArgumentInfo(
                    paramName,
                    type.declaration.qualifiedName!!.asString(),
                    type.isMarkedNullable,
                    source,
                )
                endpointInfo.arguments.add(arg)
            }
        }
    }

    private fun resolvePathAliases(bundle: RoutesBundleInfo) {
        val chainPaths = bundle.pathChain()
        for (endpoint in bundle.endpoints) {
            for (arg in endpoint.arguments) {
                if (arg.source != ParameterSource.Path) continue
                arg.openApiName = PathParamAliases.displayNameFor(
                    arg.name,
                    *(chainPaths + endpoint.path).toTypedArray()
                )
            }
        }
    }

    private fun collectEndpointFunctions(cls: KSClassDeclaration): Map<Pair<String, String>, List<KSFunctionDeclaration>> {
        val visited = mutableSetOf<KSClassDeclaration>()
        val hierarchy = mutableListOf<KSClassDeclaration>()
        fun visit(type: KSClassDeclaration) {
            if (!visited.add(type)) return
            // Reverse postorder puts each subtype before all its parents, even in a diamond.
            val parents = type.superTypes.mapNotNull { it.resolve().declaration as? KSClassDeclaration }.toList()
            parents.asReversed().forEach(::visit)
            hierarchy += type
        }
        visit(cls)

        val functions = mutableMapOf<Pair<String, String>, MutableList<KSFunctionDeclaration>>()
        for (type in hierarchy.asReversed()) {
            for (fn in type.getDeclaredFunctions()) {
                val route = getFnHttpMethodAndPath(fn) ?: continue
                functions.getOrPut(route) { mutableListOf() }.add(fn)
            }
        }
        return functions
    }

    private val annoToParameterSource = listOf(
        Body::class to ParameterSource.Body,
        Query::class to ParameterSource.Query,
        Form::class to ParameterSource.Form,
        Multipart::class to ParameterSource.Multipart,
    )

    @OptIn(KspExperimental::class)
    private fun detectParameterSourceByAnnotation(param: KSValueParameter): ParameterSource {
        for ((cls, parameterSource) in annoToParameterSource) {
            if (param.isAnnotationPresent(cls))
                return parameterSource
        }
        return ParameterSource.Path
    }

    private fun getPackageName(cls: KSClassDeclaration): String {
        val packageNameAnno = cls.annotations.find { it.shortName.asString() == "PackageName" }
        if (packageNameAnno != null)
            return packageNameAnno.arguments[0].value as String
        return options["org.darchest.kastapi.defaultRouteFnPrefix"] ?: "generated"
    }

    private fun getRouteBundlePath(cls: KSClassDeclaration): String {
        val packageNameAnno = cls.annotations.find { it.shortName.asString() == "Routes" }
        if (packageNameAnno != null)
            return packageNameAnno.arguments[0].value as String
        return ""
    }

    private fun getAddProperties(decl: KSDeclaration): List<Pair<String, String>> {
        return decl.annotations
            .filter { it.shortName.asString() == "AddProperty" }
            .mapNotNull { anno ->
                val key = anno.arguments.find { it.name?.asString() == "key" }?.value as? String
                    ?: anno.arguments.getOrNull(0)?.value as? String
                    ?: return@mapNotNull null
                val value = anno.arguments.find { it.name?.asString() == "value" }?.value as? String
                    ?: anno.arguments.getOrNull(1)?.value as? String
                    ?: return@mapNotNull null
                key to value
            }
            .toList()
    }

    private fun getTagsList(decl: KSDeclaration): List<String> {
        val anno = decl.annotations.find { it.shortName.asString() == "Tags" } ?: return emptyList()
        return (anno.arguments.firstOrNull()?.value as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
    }

    private fun getAddWrappersList(decl: KSDeclaration): List<String> {
        val list = mutableListOf<String>()
        val anno = decl.annotations.find { it.shortName.asString() == "AddWrappers" }
        if (anno != null) {
            val classes = anno.arguments[0].value as List<KSType>
            for (cls in classes)
                list += cls.declaration.qualifiedName!!.asString()
        }
        return list
    }

    private fun getRemoveWrappersList(decl: KSDeclaration): List<String> {
        val list = mutableListOf<String>()
        val anno = decl.annotations.find { it.shortName.asString() == "RemoveWrappers" }
        if (anno != null) {
            val classes = anno.arguments[0].value as List<KSType>
            for (cls in classes)
                list += cls.declaration.qualifiedName!!.asString()
        }
        return list
    }

    private fun hasRemoveAllWrappers(decl: KSDeclaration): Boolean {
        val anno = decl.annotations.find { it.shortName.asString() == "RemoveAllWrappers" }
        return anno != null
    }

    private val annoToHttpMethod = listOf(
        Delete::class.simpleName to "delete",
        Get::class.simpleName to "get",
        Head::class.simpleName to "head",
        Options::class.simpleName to "options",
        Patch::class.simpleName to "patch",
        Post::class.simpleName to "post",
        Put::class.simpleName to "put",
    )
    private fun getFnHttpMethodAndPath(fn: KSFunctionDeclaration): Pair<String, String>? {
        for ((cls, method) in annoToHttpMethod) {
            val anno = fn.annotations.find { it.shortName.getShortName() == cls }
            if (anno != null)
                return Pair(method, getFnAnnoPath(fn, anno))
        }
        return null
    }

    private fun getFnAnnoPath(fn: KSFunctionDeclaration, anno: KSAnnotation): String {
        val path = anno.arguments[0].value as String
        return path.ifBlank { fn.simpleName.asString() }
    }

    companion object {
        fun <T> collectIndexedValues(map: Map<String, T>, prefix: String): List<T> {
            val result = mutableListOf<T>()
            var index = 0
            while (true) {
                val key = "$prefix.$index"
                val value = map[key] ?: break
                result += value
                index++
            }
            return result
        }
    }
}
