/*
 * Copyright 2021-2025, Darchest and contributors.
 * Licensed under the Apache License, Version 2.0
 */

package org.darchest.kastapi.processor

import com.google.devtools.ksp.getClassDeclarationByName
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSAnnotation
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSType
import io.swagger.v3.core.util.Yaml
import io.swagger.v3.oas.models.Components
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.Operation
import io.swagger.v3.oas.models.PathItem
import io.swagger.v3.oas.models.info.Info
import io.swagger.v3.oas.models.media.*
import io.swagger.v3.oas.models.parameters.Parameter
import io.swagger.v3.oas.models.parameters.RequestBody
import io.swagger.v3.oas.models.responses.ApiResponse
import io.swagger.v3.oas.models.responses.ApiResponses
import io.swagger.v3.oas.models.security.SecurityRequirement
import io.swagger.v3.oas.models.security.SecurityScheme
import io.swagger.v3.oas.models.tags.Tag
import org.darchest.kastapi.annotations.TagsInfo
import java.util.*

typealias SchemaConverter = (String) -> Schema<*>

class OpenAPIGenerator: KastAPIGenerator() {

    private lateinit var api: OpenAPI

    override fun generateFiles(packages: Set<PackageInfo>) {
        val file = codeGenerator.createNewFileByPath(Dependencies(false), "openapi", "yaml")

        api = OpenAPI()
            .info(Info().title(getOpt("title") ?: "KastAPI API").version(getOpt("version") ?: "1.0.0"))
            .components(Components())

        for ((name, description) in collectTagDescriptions()) {
            api.addTagsItem(Tag().name(name).description(description))
        }

        for (pkg in packages) {
            val pkgPath = getOpt("package.${pkg.name}.path") ?: ""
            val securityType = getOpt("package.${pkg.name}.security")
            val securityReq = SecurityRequirement().addList("bearerAuth")
            if (securityType == "bearer") {
                val bearerScheme = SecurityScheme()
                    .type(SecurityScheme.Type.HTTP)
                    .scheme("bearer")
                api.components.addSecuritySchemes("bearerAuth", bearerScheme)
            }

            for (bundle in pkg.bundles) {
                addBundleEndpoints(api, pkgPath, securityType, securityReq, bundle)
            }
        }

        Yaml.mapper().writeValue(file, api)
    }

    private fun addBundleEndpoints(
        api: OpenAPI,
        pkgPath: String,
        securityType: String?,
        securityReq: SecurityRequirement,
        bundle: RoutesBundleInfo,
    ) {
        for (endpoint in bundle.endpoints) {

            val responses = resolveResponses(endpoint)

            val localUrl = joinUrlParts(
                pkgPath,
                PathParamAliases.rewriteForOpenApi(bundle.fullPath()),
                PathParamAliases.rewriteForOpenApi(endpoint.path),
            )
            val operationId = localUrl
                .replace("{", "")
                .replace("}", "")
                .replace("/", "_")

            val method = resolveHttpMethod(endpoint)
            val operation = Operation()
                .operationId(operationId)
                .responses(responses)

            for (tag in (bundle.tagsChain() + endpoint.tags).distinct()) {
                operation.addTagsItem(tag)
            }

            for (arg in endpoint.arguments) {
                if (arg.source == ParameterSource.Path && arg.type != applicationCallFqn) {
                    operation.addParametersItem(
                        Parameter().`in`("path")
                            .name(arg.openApiName)
                            .required(arg.canBeNull.not())
                    )
                } else if (arg.source == ParameterSource.Query) {
                    operation.addParametersItem(
                        Parameter().`in`("query")
                            .name(arg.name)
                            .required(arg.canBeNull.not())
                    )
                }
            }

            val existingPathNames = endpoint.arguments
                .filter { it.source == ParameterSource.Path }
                .flatMap { listOf(it.name, it.openApiName) }
                .toSet()

            for (ctorArg in constructorArguments(bundle, endpoint)) {
                if (ctorArg.type == applicationCallFqn)
                    continue
                if (ctorArg.name in existingPathNames || ctorArg.openApiName in existingPathNames)
                    continue
                operation.addParametersItem(
                    Parameter().`in`("path")
                        .name(ctorArg.openApiName)
                        .required(ctorArg.canBeNull.not())
                )
            }

            var requestBody: RequestBody? = null

            if (endpoint.arguments.find { it.source == ParameterSource.Form } != null) {
                val formSchema = ObjectSchema()

                for (arg in endpoint.arguments) {
                    if (arg.source != ParameterSource.Form)
                        continue

                    formSchema.addProperty(arg.name, resolver.buildSchemaByName(arg.type))
                }

                requestBody = RequestBody().content(
                    Content().addMediaType(
                        "application/x-www-form-urlencoded",
                        MediaType().schema(formSchema)
                    )
                )
            }

            if (endpoint.arguments.find { it.source == ParameterSource.Multipart } != null) {
                val formSchema = ObjectSchema()

                for (arg in endpoint.arguments) {
                    if (arg.source != ParameterSource.Multipart)
                        continue

                    formSchema.addProperty(arg.name, resolver.buildSchemaByName(arg.type))
                }

                requestBody = RequestBody().content(
                    Content().addMediaType(
                        "multipart/form-data",
                        MediaType().schema(formSchema)
                    )
                )
            }

            if (endpoint.arguments.find { it.source == ParameterSource.Body } != null) {
                var formSchema: Schema<*>? = null

                for (arg in endpoint.arguments) {
                    if (arg.source != ParameterSource.Body)
                        continue

                    formSchema = resolver.buildSchemaByName(arg.type)
                }

                requestBody = RequestBody().content(
                    Content().addMediaType(
                        "application/json",
                        MediaType().schema(formSchema)
                    )
                )
            }

            requestBody?.let { operation.requestBody(it) }
            securityType?.let { operation.security = listOf(securityReq) }

            val pathItem = PathItem()
            pathItem.operation(method, operation)

            api.path("/$localUrl", pathItem)
        }

        for (child in bundle.children) {
            addBundleEndpoints(api, pkgPath, securityType, securityReq, child)
        }
    }

    private fun collectTagDescriptions(): Map<String, String> {
        val result = linkedMapOf<String, String>()

        resolver.getSymbolsWithAnnotation(TagsInfo::class.qualifiedName!!)
            .filterIsInstance<KSClassDeclaration>()
            .filter { it.classKind == ClassKind.OBJECT }
            .forEach { decl ->
                val anno = decl.annotations.find { it.shortName.asString() == "TagsInfo" } ?: return@forEach
                val entries = anno.arguments.firstOrNull()?.value as? List<*> ?: return@forEach
                for (entry in entries) {
                    if (entry !is KSAnnotation) continue
                    val name = entry.arguments.find { it.name?.asString() == "name" }?.value as? String ?: continue
                    val description = entry.arguments.find { it.name?.asString() == "description" }?.value as? String ?: ""
                    result[name] = description
                }
            }

        return result
    }

    private fun resolveResponses(endpointInfo: EndpointInfo): ApiResponses {


        val code = if (endpointInfo.pairWithCode) "default" else
            (endpointInfo.codeOnSuccess ?: "200").toString()

        val response = resolveResponse(endpointInfo.returnType)

        return ApiResponses()
            .addApiResponse(code, response)
    }


    private fun resolveResponse(cls: String): ApiResponse {
        if (cls != "kotlin.String") {
            val openApiSchema = resolver.buildSchemaByName(cls)
            return ApiResponse()
                .content(
                    Content().addMediaType(
                        "application/json",
                        MediaType().schema(openApiSchema)
                    )
                )
        } else {
            return ApiResponse()
                .content(
                    Content().addMediaType(
                        "text/plain",
                        MediaType().schema(StringSchema())
                    )
                )
        }
    }

    private val schemaConverters = mutableMapOf<String, SchemaConverter>(

    )

    private fun getOpt(key: String): String? = options["org.darchest.kastapi.openapi.$key"]

    private fun joinUrlParts(vararg parts: String): String =
        parts.filterNot(String::isEmpty).joinToString("/") { it.trim('/') }

    private fun resolveHttpMethod(endpointInfo: EndpointInfo): PathItem.HttpMethod {
        return PathItem.HttpMethod.valueOf(endpointInfo.method!!.uppercase(Locale.getDefault()))
    }

    private fun schemaName(fqName: String): String = fqName.replace('$', '.')

    private fun schemaRef(name: String): Schema<*> =
        Schema<Any>().`$ref`("#/components/schemas/$name")

    private fun registeredSchema(name: String): Schema<*>? =
        api.components.schemas?.get(name)

    private fun Resolver.buildSchemaByName(className: String): Schema<*>? {
        val decl = getClassDeclarationByName(className) ?: return null
        return buildSchemaForClass(decl)
    }

    private fun Resolver.buildSchemaForClass(decl: KSClassDeclaration): Schema<*> {
        val fqName = decl.qualifiedName?.asString() ?: return ObjectSchema()
        inlineSchema(fqName)?.let { return it }

        val name = schemaName(fqName)
        if (registeredSchema(name) != null) {
            return schemaRef(name)
        }

        val exampleValue = decl.annotations
            .find { it.shortName.asString() == "Example" }
            ?.arguments?.find { it.name?.asString() == "value" }?.value as? String

        val schema = ObjectSchema()
        api.components.addSchemas(name, schema)

        val required = mutableListOf<String>()

        decl.getAllProperties().forEach { prop ->
            val propName = prop.simpleName.asString()
            val type = prop.type.resolve()
            val typeDecl = type.declaration
            val typeName = typeDecl.qualifiedName?.asString()

            val propSchema: Schema<*> = when {
                // string
                typeName == "kotlin.String" -> StringSchema()
                // integer
                typeName in setOf("kotlin.Int", "kotlin.Long") -> IntegerSchema()
                // number
                typeName in setOf("kotlin.Float", "kotlin.Double") -> NumberSchema()
                // boolean
                typeName == "kotlin.Boolean" -> BooleanSchema()

                // list or set
                typeName in setOf("kotlin.collections.List", "kotlin.collections.Set", "com.google.gson.JsonArray") -> {
                    val argType = type.arguments.firstOrNull()?.type?.resolve()
                    val itemsSchema = if (argType != null) {
                        resolveSchemaForKSType(argType)
                    } else StringSchema()
                    ArraySchema().items(itemsSchema)
                }

                // map
                typeName in setOf("kotlin.collections.Map", "com.google.gson.JsonObject") -> {
                    val keyType = type.arguments.getOrNull(0)?.type?.resolve()
                    val valueType = type.arguments.getOrNull(1)?.type?.resolve()
                    val additionalProps = if (valueType != null) {
                        resolveSchemaForKSType(valueType)
                    } else StringSchema()
                    ObjectSchema()
                        .additionalProperties(additionalProps)
                        .description("Map<${keyType?.declaration?.simpleName?.asString()}, ${valueType?.declaration?.simpleName?.asString()}>")
                }

                // nested object
                typeDecl is KSClassDeclaration -> buildSchemaForClass(typeDecl)

                // fallback
                else -> StringSchema()
            }

            schema.addProperty(propName, propSchema)
            if (!type.isMarkedNullable) required += propName
        }

        // наследование
        decl.superTypes.forEach { superType ->
            val superDecl = superType.resolve().declaration
            if (superDecl is KSClassDeclaration && superDecl.classKind == ClassKind.CLASS) {
                val parentFqName = superDecl.qualifiedName?.asString() ?: return@forEach
                if (inlineSchema(parentFqName) != null) return@forEach

                buildSchemaForClass(superDecl)
                val parentSchema = registeredSchema(schemaName(parentFqName)) ?: return@forEach
                parentSchema.properties?.forEach { (k, v) ->
                    if (!schema.properties.containsKey(k)) schema.addProperty(k, v)
                }
                parentSchema.required?.let { required.addAll(it) }
            }
        }

        if (required.isNotEmpty()) schema.required(required.distinct())
        if (exampleValue != null) {
            schema.example(Yaml.mapper().readValue(exampleValue, Any::class.java))
        }
        return schemaRef(name)
    }

    private fun Resolver.resolveSchemaForKSType(type: KSType): Schema<*> {
        val decl = type.declaration
        val typeName = decl.qualifiedName?.asString()

        return when (typeName) {
            "kotlin.String" -> StringSchema()
            "kotlin.Int", "kotlin.Long" -> IntegerSchema()
            "kotlin.Float", "kotlin.Double" -> NumberSchema()
            "kotlin.Boolean" -> BooleanSchema()
            "kotlin.collections.List", "kotlin.collections.Set" -> {
                val arg = type.arguments.firstOrNull()?.type?.resolve()
                val itemSchema = if (arg != null) resolveSchemaForKSType(arg) else StringSchema()
                ArraySchema().items(itemSchema)
            }
            "kotlin.collections.Map" -> {
                val valueArg = type.arguments.getOrNull(1)?.type?.resolve()
                val valueSchema = if (valueArg != null) resolveSchemaForKSType(valueArg) else StringSchema()
                ObjectSchema().additionalProperties(valueSchema)
            }
            else -> if (decl is KSClassDeclaration) buildSchemaForClass(decl) else StringSchema()
        }
    }

    private fun inlineSchema(fqName: String): Schema<*>? = when (fqName) {
        "kotlin.String" -> StringSchema()
        "kotlin.Int", "kotlin.Long" -> IntegerSchema()
        "kotlin.Float", "kotlin.Double" -> NumberSchema()
        "kotlin.Boolean" -> BooleanSchema()
        "org.darchest.kastapi.ktor.utility.InMemoryFile" -> Schema<Any>().type("string").format("binary")
        "org.darchest.kastapi.ktor.utility.UploadedFile" -> Schema<Any>().type("string").format("binary")
        "com.google.gson.JsonObject" -> ObjectSchema().additionalProperties(true)
        "com.google.gson.JsonArray" -> ArraySchema().items(StringSchema())
        else -> null
    }
}
