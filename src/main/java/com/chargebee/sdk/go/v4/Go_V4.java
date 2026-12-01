package com.chargebee.sdk.go.v4;

import static com.chargebee.GenUtil.*;
import static com.chargebee.GenUtil.firstCharLower;
import static com.chargebee.GenUtil.normalizeToLowerCamelCase;
import static com.chargebee.openapi.Extension.*;
import static com.chargebee.openapi.Resource.isListOfSubResourceSchema;
import static com.chargebee.openapi.Resource.isSubResourceSchema;
import static com.chargebee.sdk.common.Constant.*;
import static com.chargebee.sdk.go.v4.Formatter.delimiter;
import static com.chargebee.sdk.go.v4.Formatter.formatUsingDelimiter;

import com.chargebee.GenUtil;
import com.chargebee.handlebar.Inflector;
import com.chargebee.openapi.*;
import com.chargebee.openapi.Enum;
import com.chargebee.openapi.parameter.Parameter;
import com.chargebee.sdk.FileOp;
import com.chargebee.sdk.Language;
import com.chargebee.sdk.common.ActionAssist;
import com.chargebee.sdk.common.GlobalEnum;
import com.chargebee.sdk.common.ResourceAssist;
import com.chargebee.sdk.dotnet.models.OperationRequest;
import com.chargebee.sdk.dotnet.models.OperationRequestParameter;
import com.chargebee.sdk.go.v4.model.InputSubResParam;
import com.chargebee.sdk.go.v4.model.ResponseParser;
import com.chargebee.sdk.go.v4.model.SubResource;
import com.chargebee.sdk.go.v4.webhook.WebhookGenerator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.jknack.handlebars.Template;
import com.google.common.base.CaseFormat;
import io.swagger.v3.oas.models.media.*;
import java.io.IOException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Go_V4 extends Language {

  Resource activeResource;

  List<Resource> resourceList = new ArrayList<>();
  List<String> enumImport = new ArrayList<>();

  // Mapping for global enum names that differ from their x-cb-sdk-enum-api-name
  private static final Map<String, String> GLOBAL_ENUM_NAME_MAPPING =
      Map.of(
          "JurisType", "TaxJurisType",
          "Status", "GiftStatus" // Gift.status has enum api name "Status" but global is GiftStatus
          );

  // Mapping for resource-scoped enum type names that need rewriting.
  // Keys are the default full type name (e.g. "SubscriptionStatus"),
  // values are the desired replacement name.
  private static final Map<String, String> RESOURCE_ENUM_NAME_MAPPING =
      Map.of(
          // We have two resources `Alert` and `AlertStatus` with a `status` field which
          // leads to duplicate `AlertStatus` types. Rename the enum type to fix the conflict.
          "AlertStatus", "AlertStatusType");

  /**
   * Get the correct global enum type name for an attribute.
   * Some global enums have x-cb-sdk-enum-api-name that doesn't match the actual
   * global enum name.
   * For arrays, we need to check the items schema for the enum api name.
   */
  private String getGlobalEnumTypeName(Attribute attr) {
    String enumApiName = attr.getEnumApiName();
    // For array schemas, the enum api name is in the items, not the array itself
    if ((enumApiName == null || enumApiName.isEmpty())
        && attr.schema instanceof io.swagger.v3.oas.models.media.ArraySchema
        && attr.schema.getItems() != null
        && attr.schema.getItems().getExtensions() != null) {
      enumApiName = (String) attr.schema.getItems().getExtensions().get(SDK_ENUM_API_NAME);
    }
    if (enumApiName != null && !enumApiName.isEmpty()) {
      String cleanName = enumApiName.replace(".", "");
      // Check if there's a mapping for this enum name
      return GLOBAL_ENUM_NAME_MAPPING.getOrDefault(cleanName, cleanName);
    }
    // Fallback to attribute name
    return toCamelCase(attr.name);
  }

  private String applyEnumNameRewrite(String fullEnumTypeName) {
    return RESOURCE_ENUM_NAME_MAPPING.getOrDefault(fullEnumTypeName, fullEnumTypeName);
  }

  private String resolveResourceEnumTypeName(String resourceName, String attrName) {
    String defaultName =
        resourceName + CaseFormat.LOWER_UNDERSCORE.to(CaseFormat.UPPER_CAMEL, attrName);
    return applyEnumNameRewrite(defaultName);
  }

  /**
   * Check if a resource has an enum with the given name.
   * This checks if the resource has an attribute of the same name that is an
   * enum.
   */
  private boolean resourceHasEnum(String resourceName, String enumName) {
    return resourceList.stream()
        .filter(r -> r.name.equalsIgnoreCase(resourceName))
        .flatMap(r -> r.attributes().stream())
        .anyMatch(a -> a.name.equalsIgnoreCase(enumName) && a.isEnumAttribute());
  }

  public static String getJsonVal(Attribute a, boolean req) {
    String json = "`json:\"";
    if (!req) {
      json = json + a.name + ",omitempty\"`";
    } else {
      json = json + a.name + "\"`";
    }
    return json;
  }

  @Override
  public List<FileOp> generateSDK(String outputDirectoryPath, Spec spec) throws IOException {
    var resources =
        spec.resources().stream()
            .filter(resource -> !Arrays.stream(this.hiddenOverride).toList().contains(resource.id))
            .toList();
    this.resourceList = resources;
    List<FileOp> fileOps = new ArrayList<>();

    fileOps.add(new FileOp.CreateDirectory(outputDirectoryPath, ""));
    fileOps.add(generateGlobalEnumFiles(outputDirectoryPath, spec));
    fileOps.addAll(generateTelemetryFiles(outputDirectoryPath));
    fileOps.addAll(generateServices(outputDirectoryPath, resources));
    fileOps.addAll(genModels(outputDirectoryPath, resources, spec));
    fileOps.add(generateClientFile(outputDirectoryPath));
    // Generate webhook files (parser, content, handler)
    {
      Template parserTemplate = getTemplateContent("webhook");
      Template contentTemplate = getTemplateContent("webhookContent");
      Template handlerTemplate = getTemplateContent("webhookHandler");
      fileOps.addAll(
          WebhookGenerator.generate(
              outputDirectoryPath, spec, parserTemplate, contentTemplate, handlerTemplate));
    }

    return fileOps;
  }

  private List<FileOp> generateTelemetryFiles(String outputDirectoryPath) throws IOException {
    final String telemetryDir = outputDirectoryPath + "/telemetry";
    final String[] telemetryFiles = {
      "attribute_keys.go",
      "request_telemetry_context.go",
      "request_telemetry_error.go",
      "request_telemetry_result.go",
      "telemetry_adapter.go",
      "telemetry_support.go"
    };
    final String[] templateKeys = {
      "telemetryAttributeKeys",
      "telemetryRequestContext",
      "telemetryRequestError",
      "telemetryRequestResult",
      "telemetryAdapter",
      "telemetrySupport"
    };

    List<FileOp> fileOps = new ArrayList<>();
    fileOps.add(new FileOp.CreateDirectory(telemetryDir, ""));

    for (int i = 0; i < telemetryFiles.length; i++) {
      Template template = getTemplateContent(templateKeys[i]);
      fileOps.add(new FileOp.WriteString(telemetryDir, telemetryFiles[i], template.apply("")));
    }

    return fileOps;
  }

  private boolean hasJSONObjectCols(Resource r) {
    boolean hasJsonAttr =
        r.attributes().stream()
            .filter(com.chargebee.openapi.Attribute::isNotHiddenAttribute)
            .anyMatch(a -> dataType(a.schema, a.name).equals(Constants.JSON_RAW_MESSAGE));

    boolean hasJsonSubResAttr =
        !r.subResources().stream()
            .filter(
                sr ->
                    sr.attributes().stream()
                        .filter(com.chargebee.openapi.Attribute::isNotHiddenAttribute)
                        .anyMatch(
                            a -> dataType(a.schema, a.name).equals(Constants.JSON_RAW_MESSAGE)))
            .toList()
            .isEmpty();

    boolean hasJsonResponseParam =
        r.getSortedAction().stream()
            .flatMap(action -> action.response().responseParameters(this).stream())
            .anyMatch(resp -> Constants.JSON_RAW_MESSAGE.equals(resp.getType()));

    return hasJsonAttr || hasJsonSubResAttr || hasJsonResponseParam;
  }

  public boolean hasExternalEnumCols(Resource res) {
    List<Attribute> extCols = res.getSortedResourceAttributes();
    for (Attribute attribute : extCols) {
      if (attribute.isEnumAttribute() && attribute.isGenSeparate()) {
        return true;
      }
    }
    for (Action action : res.getSortedAction()) {
      for (Parameter requestParams : action.requestBodyParameters()) {
        com.chargebee.openapi.Attribute attribute =
            new Attribute(requestParams.getName(), requestParams.schema, requestParams.isRequired);
        if (attribute.isEnumAttribute() && attribute.isExternalEnum()) {
          return true;
        }
        for (Attribute subAttribute : attribute.attributes()) {
          if (subAttribute.isEnumAttribute() && subAttribute.isGenSeparate()) {
            return true;
          }
        }
      }
      for (Parameter requestParams : action.queryParameters()) {
        com.chargebee.openapi.Attribute attribute =
            new Attribute(requestParams.getName(), requestParams.schema, requestParams.isRequired);
        if (attribute.isEnumAttribute() && attribute.isExternalEnum()) {
          return true;
        }
      }
    }
    for (Attribute subResourceAttribute : res.getSortedResourceAttributes()) {
      if (subResourceAttribute.isSubResource() && !subResourceAttribute.isDependentAttribute()) {
        for (Attribute attribute : subResourceAttribute.attributes()) {
          if (attribute.isEnumAttribute() && attribute.isGenSeparate()) {
            return true;
          }
        }
      }
    }
    return false;
  }

  private void addEnumImport(String enumName) {
    enumImport.add(enumName);
  }

  private List<String> organizeImportEnums() {
    List<String> consolidatedEnums = new ArrayList<>();
    Pattern pattern = Pattern.compile("(\\w+)Enum");
    enumImport.forEach(
        a -> {
          Matcher matcher = pattern.matcher(a);
          if (matcher.find() && !consolidatedEnums.contains(matcher.group(1)))
            consolidatedEnums.add(matcher.group(1));
        });
    return consolidatedEnums.stream().toList();
  }

  private String getImportFiles() {
    List<String> consolidatedEnum = organizeImportEnums();
    StringJoiner buf = new StringJoiner("\n");
    if (hasJSONObjectCols(activeResource)) {
      buf.add("\t\"encoding/json\"");
    }
    // if (hasExternalEnumCols(activeResource)) {
    // buf.add("\t\"github.com/chargebee/chargebee-go/v3/enum\"");
    // }
    // if (!getOperRequestClasses(activeResource).isEmpty()
    // && (hasFilterParams() || isExportResource())) {
    // buf.add("\t\"github.com/chargebee/chargebee-go/v3/filter\"");
    // }
    // if (!getDependentResource(activeResource).isEmpty()) {
    // for (Attribute dr : getDependentResource(activeResource)) {
    // var refModelName = singularize(dr.name.replace("_", ""));
    // if (dr.isDependentAttribute()
    // && resourceList.stream().noneMatch(r -> r.id.contains(singularize(dr.name))))
    // {
    // if (dr.subResourceName() != null) {
    // refModelName = dr.subResourceName().toLowerCase();
    // } else {
    // refModelName = refModelName.replace(activeResource.id, "");
    // }
    // }
    // buf.add("\t\"github.com/chargebee/chargebee-go/v3/" + refModelName + "\"");
    // }
    // }
    // if (!getSubResource(activeResource).isEmpty()) {
    // for (Attribute sr : getSubResource(activeResource)) {
    // for (Attribute nestedSubRes :
    // sr.attributes().stream()
    // .filter(
    // (attr ->
    // attr.isDependentAttribute()
    // || attr.isGlobalResourceReference()
    // && attr.name != "error_detail")) // error detail is handled below
    // .toList()) {
    // buf.add(
    // "\t\"github.com/chargebee/chargebee-go/v3/"
    // + singularize(nestedSubRes.name.replace("_", "").toLowerCase())
    // + "\"");
    // }
    // }
    // }
    // if (activeResource.name.equalsIgnoreCase("PaymentIntent")) {
    // buf.add("\t\"github.com/chargebee/chargebee-go/v3/gatewayerrordetail\"");
    // }
    // String currentPkg =
    // CaseFormat.UPPER_CAMEL
    // .to(CaseFormat.LOWER_UNDERSCORE, activeResource.name)
    // .replace("_", "");
    // consolidatedEnum.forEach(
    // a -> {
    // if (!getCamelClazName(a).toLowerCase().equals(currentPkg)) {
    // buf.add(
    // "\t"
    // + getCamelClazName(a)
    // + Constants.ENUM_MODEL_IMPORT
    // + getCamelClazName(a).toLowerCase()
    // + Constants.ENUM);
    // }
    // });
    if (buf.toString().isEmpty()) {
      return "";
    } else {
      return "\nimport (\n" + buf + "\n)" + "\n";
    }
  }

  public String getCamelClazName(String name) {
    return CaseFormat.UPPER_CAMEL.to(CaseFormat.LOWER_CAMEL, name);
  }

  private List<Attribute> getDependentResource(Resource resource) {
    return resource.attributes().stream()
        .filter(com.chargebee.openapi.Attribute::isDependentAttribute)
        .toList();
  }

  private List<Attribute> getSubResource(Resource resource) {
    return resource.attributes().stream()
        .filter(com.chargebee.openapi.Attribute::isSubResource)
        .toList();
  }

  public Boolean isExportResource() {
    return "Export".equals(activeResource.name);
  }

  public boolean hasFilterParams() {
    List<OperationRequest> op = getOperRequestClasses(activeResource);
    for (OperationRequest oper : op) {
      for (OperationRequestParameter p : oper.getParams()) {
        if (p.isListParam()) {
          return true;
        }
      }
    }
    return false;
  }

  private List<OperationRequest> getOperRequestClasses(Resource res) {
    List<OperationRequest> operationRequests = new ArrayList<>();
    for (Action action : res.getSortedAction()) {
      OperationRequest operationRequest = new OperationRequest();
      operationRequest.setParams(getOperationParams(action));
      operationRequests.add(operationRequest);
    }
    return operationRequests;
  }

  private String getName(String name) {
    return CaseFormat.LOWER_UNDERSCORE.to(CaseFormat.UPPER_CAMEL, name);
  }

  public String dataTypeForForFilterAttribute(Attribute attribute) {
    if (!attribute.attributes().isEmpty()
        && attribute.attributes().stream().anyMatch(a -> a.schema instanceof ObjectSchema)) {
      attribute = attribute.attributes().get(0);
    }
    if (attribute.isFilterAttribute() && attribute.schema instanceof ObjectSchema) {
      return dataType(attribute.schema, attribute.name);
    }
    if (attribute.isFilterAttribute()) {
      return attribute.getFilterType();
    }
    if (attribute.isEnumAttribute()) {
      if (attribute.isDeprecated()) {
        return getName(attribute.name + Constants.UNDERSCORE_ENUM);
      }
      if (attribute.isGlobalEnumAttribute()) {
        return "ChargeBee.Models.Enums." + getName(attribute.name + Constants.UNDERSCORE_ENUM);
      }

      // return (activeResource.name) + "." + getName(attribute.name +
      // Constants.UNDERSCORE_ENUM);
      return getName(attribute.name + Constants.UNDERSCORE_ENUM);
    }
    return dataType(attribute.schema, attribute.name);
  }

  private boolean isMoneyColumn(Schema schema) {
    return schema.getExtensions() != null
        && schema.getExtensions().get(IS_MONEY_COLUMN) != null
        && (boolean) schema.getExtensions().get(IS_MONEY_COLUMN);
  }

  private boolean isMultiFilterAttribute(Parameter queryParameter) {
    Attribute attribute =
        new Attribute(queryParameter.getName(), queryParameter.schema, queryParameter.isRequired);
    return attribute.isMultiAttribute();
  }

  private void handleOperationListAttribute(
      Action action,
      Parameter queryParameter,
      List<OperationRequestParameter> operationRequestParameters,
      String parentName) {
    Attribute attribute =
        new Attribute(queryParameter.getName(), queryParameter.schema, queryParameter.isRequired);
    if (queryParameter.isHiddenFromSDK()) return;
    if (queryParameter.isPaginationProperty()) return;
    if (!attribute.attributes().isEmpty()
        && attribute.attributes().stream()
            .noneMatch(com.chargebee.openapi.Attribute::isNotHiddenAttribute)) return;
    OperationRequestParameter operationRequestParameter = new OperationRequestParameter();
    operationRequestParameter.setHidden(queryParameter.isHiddenFromSDK());
    operationRequestParameter.setDeprecated(queryParameter.isDeprecated());
    operationRequestParameter.setListParam(
        attribute.isFilterAttribute() && !attribute.isEnumAttribute());
    operationRequestParameter.setListType(dataTypeForForFilterAttribute(attribute));
    operationRequestParameter.setDotNetType(dataTypeForForFilterAttribute(attribute));
    operationRequestParameter.setVarName(GenUtil.getVarName(queryParameter.getName()));
    if (attribute.attributes().isEmpty()
        || attribute.attributes().stream().noneMatch(a -> a.schema instanceof ObjectSchema)) {
      if (parentName == null) {
        operationRequestParameter.setDotNetMethName(
            Inflector.capitalize(getName(queryParameter.getName())));
        operationRequestParameter.setName(queryParameter.getName());
      } else {
        operationRequestParameter.setDotNetMethName(
            Inflector.capitalize(getName(parentName)) + toClazName(queryParameter.getName()));
        operationRequestParameter.setName(parentName + "[" + queryParameter.getName() + "]");
      }
    }
    operationRequestParameter.setMulti(isMultiFilterAttribute(queryParameter));
    operationRequestParameter.setSupportsPresenceFilter(attribute.isPresenceOperatorSupported());
    if (attribute.name.equals(Constants.SORT_BY)) {
      operationRequestParameter.setListParam(true);
      operationRequestParameter.setSortParam(true);
    }
    if (!(attribute.attributes().isEmpty()
        || attribute.attributes().stream().noneMatch(a -> a.schema instanceof ObjectSchema))) {
      for (Attribute subAttribute : attribute.attributes()) {
        handleOperationListAttribute(
            action,
            new Parameter(subAttribute.name, subAttribute.schema, subAttribute.isRequired),
            operationRequestParameters,
            queryParameter.getName());
      }
    } else {
      operationRequestParameters.add(operationRequestParameter);
    }
  }

  private List<OperationRequestParameter> getOperationParams(Action action) {
    List<OperationRequestParameter> operationRequestParameters = new ArrayList<>();
    for (Parameter queryParameter : action.queryParameters()) {
      handleOperationListAttribute(action, queryParameter, operationRequestParameters, null);
    }
    for (Parameter requestBodyParameter : action.requestBodyParameters()) {
      Attribute attribute =
          new Attribute(
              requestBodyParameter.getName(),
              requestBodyParameter.schema,
              requestBodyParameter.isRequired);
      if (requestBodyParameter.isHiddenFromSDK()) continue;
      if (requestBodyParameter.isCompositeArrayBody()) continue;
      if (requestBodyParameter.isCompositeArrayBody()) continue;
      if (!attribute.isFilterAttribute() && !attribute.attributes().isEmpty()) continue;
      if (attribute.isFilterAttribute()) {
        handleOperationListAttribute(
            action, requestBodyParameter, operationRequestParameters, null);
      } else {
        OperationRequestParameter operationRequestParameter = new OperationRequestParameter();
        operationRequestParameter.setHidden(requestBodyParameter.isHiddenFromSDK());
        operationRequestParameter.setDeprecated(requestBodyParameter.isDeprecated());
        operationRequestParameter.setDotNetMethName(
            Inflector.capitalize(getVarName(requestBodyParameter.getName())));
        operationRequestParameter.setVarName(GenUtil.getVarName(requestBodyParameter.getName()));
        operationRequestParameter.setName(requestBodyParameter.getName());
        operationRequestParameter.setSupportsPresenceFilter(
            attribute.isPresenceOperatorSupported());
        operationRequestParameter.setMulti(isMultiFilterAttribute(requestBodyParameter));
        operationRequestParameters.add(operationRequestParameter);
      }
    }
    return operationRequestParameters;
  }

  @Override
  protected Map<String, String> templatesDefinition() {
    return Map.ofEntries(
        Map.entry("globalEnums", "/templates/go/v4/globalEnums.go.hbs"),
        Map.entry("enums", "/templates/go/v4/enums.go.hbs"),
        Map.entry("services", "/templates/go/v4/services.go.hbs"),
        Map.entry("models", "/templates/go/v4/models.go.hbs"),
        Map.entry("responses", "/templates/go/v4/responses.go.hbs"),
        Map.entry("client", "/templates/go/v4/client.go.hbs"),
        Map.entry("exceptions", "/templates/go/v4/api_error.go.hbs"),
        Map.entry("webhook", "/templates/go/v4/webhook.go.hbs"),
        Map.entry("webhookContent", "/templates/go/v4/webhookContent.go.hbs"),
        Map.entry("webhookHandler", "/templates/go/v4/webhookHandler.go.hbs"),
        Map.entry("telemetryAttributeKeys", "/templates/go/telemetry/attribute_keys.go.hbs"),
        Map.entry(
            "telemetryRequestContext", "/templates/go/telemetry/request_telemetry_context.go.hbs"),
        Map.entry(
            "telemetryRequestError", "/templates/go/telemetry/request_telemetry_error.go.hbs"),
        Map.entry(
            "telemetryRequestResult", "/templates/go/telemetry/request_telemetry_result.go.hbs"),
        Map.entry("telemetryAdapter", "/templates/go/telemetry/telemetry_adapter.go.hbs"),
        Map.entry("telemetrySupport", "/templates/go/telemetry/telemetry_support.go.hbs"));
  }

  private FileOp generateClientFile(String outputDirectoryPath) throws IOException {
    Template clientTemplate = getTemplateContent("client");
    List<Map<String, String>> resourceNames =
        this.resourceList.stream()
            .filter(r -> !r.getSortedAction().isEmpty())
            .map(r -> Map.of("name", r.name))
            .toList();
    String content = clientTemplate.apply(Map.of("resources", resourceNames));
    return new FileOp.WriteString(outputDirectoryPath, "client.go", content);
  }

  private FileOp generateGlobalEnumFiles(String outDirectoryPath, Spec spec) throws IOException {
    List<Enum> globalEnums = new ArrayList<>(spec.globalEnums());
    // A gen-separate list enum is referenced by its global name. Write that
    // type only when it is not already a component schema. Existing enums,
    // including EventType, are left as they are.
    addMissingSeparateListEnum(globalEnums);
    Template globalEnumTemplate = getTemplateContent("globalEnums");

    List<Map<String, Object>> enumList =
        new ArrayList<>(
            globalEnums.stream()
                .sorted(Comparator.comparing(e -> e.name))
                // Exclude EventType as it's generated in the webhook package
                .filter(e -> !e.name.equals("EventType"))
                .map(e -> new GlobalEnum(e).template())
                .toList());

    // Generate webhook event type enum
    var webhookInfo = spec.extractWebhookInfo(true);
    if (!webhookInfo.isEmpty()) {
      enumList.addAll(generateWebhookEventTypeEnum(webhookInfo));
    }

    var content = globalEnumTemplate.apply(Map.of("globalEnums", enumList));
    return new FileOp.WriteString(outDirectoryPath, "types.go", content);
  }

  private void addMissingSeparateListEnum(List<Enum> globalEnums) {
    Set<String> names = new HashSet<>();
    for (Enum existing : globalEnums) {
      names.add(existing.name);
    }
    for (Resource resource : resourceList) {
      for (Attribute attribute : resource.getSortedResourceAttributes()) {
        addSeparateListEnumIfMissing(attribute, globalEnums, names);
        if (!attribute.isSubResource()) {
          continue;
        }
        for (Attribute subAttribute : attribute.attributes()) {
          addSeparateListEnumIfMissing(subAttribute, globalEnums, names);
        }
      }
    }
  }

  private void addSeparateListEnumIfMissing(
      Attribute attribute, List<Enum> globalEnums, Set<String> names) {
    if (!attribute.isListOfEnum()
        || !attribute.isGenSeparate()
        || !attribute.isGlobalEnumAttribute()) {
      return;
    }
    String enumName = getGlobalEnumTypeName(attribute);
    if (enumName == null || enumName.isEmpty() || names.contains(enumName)) {
      return;
    }
    names.add(enumName);
    globalEnums.add(new Enum(enumName, attribute.schema));
  }

  private Map<String, Object> resourceEnumTemplate(Enum e, String resourceName) {
    var _enum = new GlobalEnum(e);
    _enum.setResourceName(resourceName);
    return _enum.template();
  }

  private List<Map<String, Object>> generateWebhookEventTypeEnum(
      List<Map<String, String>> webhookInfo) {
    List<Map<String, String>> possibleValues =
        webhookInfo.stream()
            .map(info -> info.get("type"))
            .filter(Objects::nonNull)
            .distinct()
            .sorted()
            .map(type -> Map.of("name", type))
            .toList();

    List<Map<String, Object>> enumData =
        List.of(Map.of("name", "EventType", "possibleValues", possibleValues));

    return enumData;
  }

  private List<FileOp> generateServices(String outputDirectoryPath, List<Resource> resources)
      throws IOException {
    List<FileOp> fileOps = new ArrayList<>();

    Template actionTemplates = getTemplateContent("services");
    for (var resource : resources) {
      String fileName = CaseFormat.LOWER_CAMEL.to(CaseFormat.LOWER_UNDERSCORE, resource.name);
      if (resource.actions.isEmpty()) {
        // All operations for this resource were removed from the spec — delete the stale service
        // file.
        fileOps.add(new FileOp.DeleteFile(outputDirectoryPath, fileName + "_service.go"));
        continue;
      }
      if (!resource.actions.isEmpty()) {
        var actionPayload = resource.templateParams(this);
        List<Map<String, Object>> actions =
            (List<Map<String, Object>>) actionPayload.get("actions");
        List<Map<String, Object>> mutableActions = new ArrayList<>();

        for (Map<String, Object> action : actions) {
          Map<String, Object> mutableAction = new HashMap<>(action);
          mutableAction.put("goParamName", toCamelCase((String) action.get("name")));
          mutableAction.put("goActionName", toCamelCase((String) action.get("name")));
          mutableAction.put(
              "telemetryOperation", firstCharLower(toCamelCase((String) action.get("name"))));

          boolean hasPathParam = Boolean.TRUE.equals(action.get("hasPathParameters"));
          boolean hasBodyOrQueryParams =
              Boolean.TRUE.equals(action.get("hasRequestBodyParameters"))
                  || Boolean.TRUE.equals(action.get("hasQueryParameters"));
          // Actions whose only input is the path parameter carry it on the request type instead of
          // a bare string argument, so callers can also set a context, headers and so on.
          mutableAction.put("hasIdArg", hasPathParam && hasBodyOrQueryParams);
          mutableAction.put("hasRequestArg", hasPathParam || hasBodyOrQueryParams);

          mutableActions.add(mutableAction);
        }

        actionPayload.put("telemetryResource", normalizeToLowerCamelCase(resource.id));
        actionPayload.put("actions", mutableActions);
        if (mutableActions.isEmpty()) continue;
        var content = actionTemplates.apply(actionPayload);
        String dirName =
            CaseFormat.LOWER_CAMEL.to(CaseFormat.LOWER_UNDERSCORE, resource.name).replace("_", "");
        fileOps.add(new FileOp.WriteString(outputDirectoryPath, fileName + "_service.go", content));
      }
    }
    return fileOps;
  }

  private List<FileOp> genModels(String outputDirectoryPath, List<Resource> resources, Spec spec)
      throws IOException {
    List<FileOp> fileOps = new ArrayList<>();

    // Get global enum names to avoid collisions
    Set<String> globalEnumNames =
        spec.globalEnums().stream().map(e -> e.name).collect(java.util.stream.Collectors.toSet());

    Template modelTemplate = getTemplateContent("models");
    Template responseTemplate = getTemplateContent("responses");
    for (var res : resources) {
      if (SDK_DEBUG && !DEBUG_RESOURCE.contains(res.name)) continue;
      activeResource = res;

      StringBuffer buf = new StringBuffer(Constants.FILE_HEADER);
      buf.append(getImportFiles());

      // enums
      List<Enum> resourceAssistEnums = new ResourceAssist().setResource(res).goEnums();
      List<Enum> schemaLessEnums = SchemaLessEnumParser.getSchemalessEnum(res, resourceList);
      if (!resourceAssistEnums.isEmpty() || !schemaLessEnums.isEmpty()) {
        buf.append(genModelEnums(res.name, resourceAssistEnums, schemaLessEnums, globalEnumNames));
      }

      enumImport.clear();

      // main resource
      com.chargebee.sdk.go.v4.model.Resource goRes = new com.chargebee.sdk.go.v4.model.Resource();
      goRes.setPkgName(
          CaseFormat.UPPER_CAMEL.to(CaseFormat.LOWER_UNDERSCORE, res.name).replace("_", ""));
      goRes.setClazName(res.name);
      goRes.setCols(getCols());
      goRes.setHasCustomFields(activeResource.isCustomFieldSupported());

      List<SubResource> subResourceList = new ArrayList<>();
      for (Resource subResource : activeResource.subResources()) {
        String clazName = singularize(subResource.name);
        boolean alreadyExists =
            subResourceList.stream().anyMatch(sr -> sr.getClazName().equals(clazName));
        if (alreadyExists) continue;
        SubResource sr = new SubResource();
        sr.setClazName(clazName);
        sr.setCols(getSubResourceCols(subResource));
        subResourceList.add(sr);
      }
      goRes.setSubResources(subResourceList);

      // operations
      List<com.chargebee.sdk.go.v4.model.Operation> operations = new ArrayList<>();
      for (Action action : activeResource.getSortedAction()) {
        com.chargebee.sdk.go.v4.model.Operation operation =
            new com.chargebee.sdk.go.v4.model.Operation();
        List<InputSubResParam> inputSubResParamList = new ArrayList<>();
        operation.setClazName(toClazName(action.name, "Request"));
        operation.setHasInputParams(hasInputParams(action));
        operation.setHasOnlyPathParam(
            !hasInputParams(action) && !action.pathParameters().isEmpty());
        operation.setInputParams(inputParams(action));
        operation.setHttpRequestType(action.httpRequestType.toString());

        ResponseParser goOperationResponse =
            new ResponseParser(
                action, activeResource.name, action.response().responseParameters(this));
        com.chargebee.sdk.go.v4.model.Response goResponse =
            new com.chargebee.sdk.go.v4.model.Response();
        goResponse.setClassName(goOperationResponse.className());
        goResponse.setResponseParams(goOperationResponse.actionResponseParams());
        goResponse.setSubResponseClassName(goOperationResponse.subResponseClassName());
        goResponse.setSubResponseParams(goOperationResponse.subResponseParams());
        operation.setOperationResponses(goResponse);

        ActionAssist actionAssist =
            ActionAssist.of(action)
                .withFlatMultiAttribute(false)
                .withPagination(true)
                .withFilterSubResource(true);
        for (Attribute subResource : actionAssist.consolidatedSubParams()) {
          InputSubResParam inputSubResParam = new InputSubResParam();
          inputSubResParam.setMethodName(toCamelCase(action.name));
          inputSubResParam.setCamelSingularResName(toCamelCase(singularize(subResource.name)));
          inputSubResParam.setCamelResName(toCamelCase(subResource.name));
          inputSubResParam.setMulti(subResource.isCompositeArrayRequestBody());
          inputSubResParam.setSubParams(subParams(subResource));
          inputSubResParamList.add(inputSubResParam);
        }
        operation.setInputSubResParams(inputSubResParamList);
        operations.add(operation);
      }
      goRes.setOperations(operations);
      goRes.setImportFiles(getImportFiles());
      // if (goRes.getImportFiles() != null && !goRes.getImportFiles().isEmpty()) {
      // buf.insert(0, goRes.getImportFiles());
      // }
      goRes.setResponseImports(getResponseImports(res));
      ObjectMapper oMapper = new ObjectMapper();
      // models and enums
      buf.append(modelTemplate.apply(oMapper.convertValue(goRes, Map.class)));
      // request and response
      if (!goRes.getOperations().isEmpty()) {
        buf.append(responseTemplate.apply(oMapper.convertValue(goRes, Map.class)));
      }

      String modelFileName = CaseFormat.LOWER_CAMEL.to(CaseFormat.LOWER_UNDERSCORE, res.name);
      fileOps.add(
          new FileOp.WriteString(outputDirectoryPath, modelFileName + ".go", buf.toString()));
    }
    return fileOps;
  }

  private String getResponseImports(Resource res) {
    Set<String> imports = new HashSet<>();
    for (Action action : res.getSortedAction()) {
      for (com.chargebee.sdk.common.model.OperationResponse r :
          action.response().responseParameters(this)) {
        extractImports(r, res.name, imports);
      }
    }
    StringJoiner buf = new StringJoiner("\n");
    for (String imp : imports) {
      buf.add("\t\"" + imp + "\"");
    }
    if (buf.length() > 0) {
      return "\nimport (\n" + buf.toString() + "\n)";
    }
    return "";
  }

  private void extractImports(
      com.chargebee.sdk.common.model.OperationResponse r,
      String activeResourceName,
      Set<String> imports) {
    String type = r.getType();
    if (type != null
        && !type.equals("Any")
        && !type.equals("unknown")
        && !ResponseParser.isGoDataType(type)) {
      if (!type.equalsIgnoreCase(activeResourceName)) {
        String pkg = CaseFormat.UPPER_CAMEL.to(CaseFormat.LOWER_CAMEL, type).toLowerCase();
        imports.add("github.com/chargebee/chargebee-go/v3/" + pkg);
      }
    }
    if (r.isListResponse() && r.getListResponse() != null) {
      for (com.chargebee.sdk.common.model.OperationResponse sub : r.getListResponse()) {
        extractImports(sub, activeResourceName, imports);
      }
    }
  }

  private String subParams(Attribute subParam) {
    String type = "";
    StringJoiner buf = new StringJoiner("\n");
    String subResName = toCamelCase(singularize(subParam.name));

    for (Attribute attribute :
        subParam.attributes().stream().filter(Attribute::isNotHiddenAttribute).toList()) {
      if (attribute.isHiddenParameter()) continue;
      if (attribute.isFilterAttribute()) {
        buf.add(
            "\t"
                + String.join(
                    delimiter,
                    toCamelCase(attribute.name),
                    Constants.FILTER + filterType(attribute.schema),
                    getJsonVal(attribute, attribute.isRequired)));
      } else if (attribute.isEnumAttribute()) {
        if (attribute.isGlobalEnumAttribute()) {
          // For global enums, use the global enum type name from the spec
          type = getGlobalEnumTypeName(attribute);
        } else if (attribute.isExternalEnum() || resourceHasEnum(subResName, attribute.name)) {
          type = applyEnumNameRewrite(subResName + toCamelCase(attribute.name));
        } else {
          if (subResName.equals(activeResource.name)) {
            type = applyEnumNameRewrite(activeResource.name + toCamelCase(attribute.name));
          } else {
            type =
                applyEnumNameRewrite(
                    activeResource.name + subResName + toCamelCase(attribute.name));
          }
        }
        // addEnumImport(type);
        buf.add(
            "\t"
                + String.join(
                    delimiter,
                    toCamelCase(attribute.name),
                    type,
                    getJsonVal(attribute, attribute.isRequired)));
      } else if (attribute.schema.getItems() != null) {
        buf.add(
            "\t"
                + String.join(
                    delimiter,
                    toCamelCase(attribute.name),
                    getGoType(attribute.schema.getItems(), attribute.name),
                    getJsonVal(attribute, attribute.isRequired)));
      } else {
        buf.add(
            "\t"
                + String.join(
                    delimiter,
                    toCamelCase(attribute.name),
                    getGoType(attribute.schema, attribute.name),
                    getJsonVal(attribute, attribute.isRequired)));
      }
    }
    return formatUsingDelimiter(buf.toString());
  }

  public List<Attribute> getInputSubResParams(Action action) {
    List<Attribute> subResources = new ArrayList<>();
    List<Parameter> params = new ArrayList<>();
    params.addAll(action.requestBodyParameters());
    params.addAll(action.queryParameters());
    List<Attribute> attributes =
        params.stream()
            .map(p -> new Attribute(p.getName(), p.schema, p.isRequired))
            .filter(Attribute::isNotHiddenAttribute)
            .sorted(Comparator.comparing(Attribute::sortOrder))
            .toList();
    for (Attribute attribute : attributes) {
      if (attribute.isSubResource()
          || attribute.isCompositeArrayRequestBody()
          || (!attribute.attributes().isEmpty()
              && attribute.attributes().get(0).isNotHiddenAttribute()
              && attribute.attributes().get(0).isSubResource())) {
        subResources.add(attribute);
      }
    }
    return subResources;
  }

  private boolean hasInputParams(Action a) {
    return !(a.requestBodyParameters().isEmpty() && a.queryParameters().isEmpty());
  }

  private String inputParams(Action action) {
    String type = "";
    StringJoiner buf = new StringJoiner("\n");
    HashMap<String, Integer> m = new HashMap<>();
    ActionAssist actionAssist =
        ActionAssist.of(action)
            .withFlatOuterEntries(true)
            .withPagination(true)
            .withOnlyPagination(true)
            .withFilterSubResource(true);
    for (Attribute attribute : actionAssist.getAllAttribute()) {
      if (attribute.isDeprecated()) continue;
      if (attribute.isSubResource() || attribute.isCompositeArrayRequestBody()) {
        if (m.containsKey(attribute.name)) {
          continue;
        } else {
          m.put(attribute.name, 1);
          type =
              "*"
                  + activeResource.name
                  + firstCharUpper(action.name)
                  + toCamelCase(singularize(attribute.name));
          if (attribute.isCompositeArrayRequestBody()) {
            type = "[]" + type;
          }
          // addEnumImport(type);
          buf.add(
              "\t"
                  + String.join(
                      delimiter,
                      toCamelCase(attribute.name),
                      type,
                      "`json:\"" + attribute.name + ",omitempty\"`"));
          continue;
        }
      }

      boolean req = attribute.isRequired;
      if (attribute.name.equals(Constants.SORT_BY)) {
        var dataType = dataType(attribute.schema, attribute.name);
        if (dataType.equalsIgnoreCase("string")) {
          buf.add(
              "\t"
                  + String.join(
                      delimiter,
                      toCamelCase(attribute.name),
                      dataType(attribute.schema, attribute.name),
                      getJsonVal(attribute, req)));
        } else
          buf.add(
              "\t"
                  + String.join(
                      delimiter,
                      toCamelCase(attribute.name),
                      Constants.FILTER + dataType(attribute.schema, attribute.name),
                      getJsonVal(attribute, req)));
      } else if (attribute.isEnumAttribute() && !attribute.isFilterAttribute()) {
        if (attribute.isListOfEnum()) {
          type = getListOfEnumTypeForAttribute(attribute);
        } else if (attribute.isGlobalEnumAttribute()) {
          // For global enums, use the global type name from the spec
          type = getGlobalEnumTypeName(attribute);
        } else if (attribute.isGenSeparate()) {
          type = applyEnumNameRewrite(activeResource.name + toClazName(attribute.name));
        } else {
          type = applyEnumNameRewrite(activeResource.name + toClazName(attribute.name));
        }
        buf.add(
            "\t"
                + String.join(
                    delimiter, toCamelCase(attribute.name), type, getJsonVal(attribute, req)));
      } else if (attribute.isFilterAttribute()) {
        if (!attribute.attributes().isEmpty() && attribute.attributes().get(0).isSubResource()) {
          buf.add(
              "\t"
                  + String.join(
                      delimiter,
                      toCamelCase(attribute.name),
                      "*"
                          + activeResource.name
                          + toCamelCase(action.name)
                          + toCamelCase(attribute.name),
                      getJsonVal(attribute, req)));
        } else {
          buf.add(
              "\t"
                  + String.join(
                      delimiter,
                      toCamelCase(attribute.name),
                      Constants.FILTER + dataType(attribute.schema, attribute.name),
                      getJsonVal(attribute, req)));
        }
      } else {
        buf.add(
            "\t"
                + String.join(
                    delimiter,
                    toCamelCase(attribute.name),
                    getGoType(attribute.schema, attribute.name),
                    getJsonVal(attribute, req)));
      }
    }
    return formatUsingDelimiter(buf.toString());
  }

  private StringBuffer genModelEnums(
      String resourceName,
      List<Enum> resourceAssistEnums,
      List<Enum> schemaLessEnums,
      Set<String> globalEnumNames)
      throws IOException {
    StringBuffer buf = new StringBuffer();
    Template enumTemplate = getTemplateContent("enums");

    // Combine all enums and deduplicate by name, also skip if collides with global
    // enum
    Set<String> seenEnumNames = new HashSet<>();
    List<Map<String, Object>> allEnums = new ArrayList<>();

    for (Enum e : resourceAssistEnums) {
      Map<String, Object> enumMap = this.resourceEnumTemplate(e, resourceName);
      if (!enumMap.isEmpty()) {
        String enumName = (String) enumMap.get("name");
        String fullName =
            resourceName + CaseFormat.LOWER_UNDERSCORE.to(CaseFormat.UPPER_CAMEL, enumName);
        if (globalEnumNames.contains(fullName)) {
          continue;
        }
        if (!seenEnumNames.contains(fullName)) {
          seenEnumNames.add(fullName);
          String rewritten = applyEnumNameRewrite(fullName);
          if (!rewritten.equals(fullName)) {
            enumMap = new HashMap<>(enumMap);
            enumMap.put("overrideFullName", rewritten);
          }
          allEnums.add(enumMap);
        }
      }
    }

    for (Enum e : schemaLessEnums) {
      Map<String, Object> enumMap = this.resourceEnumTemplate(e, resourceName);
      if (!enumMap.isEmpty()) {
        String enumName = (String) enumMap.get("name");
        String fullName =
            resourceName + CaseFormat.LOWER_UNDERSCORE.to(CaseFormat.UPPER_CAMEL, enumName);
        if (globalEnumNames.contains(fullName)) {
          continue;
        }
        if (!seenEnumNames.contains(fullName)) {
          seenEnumNames.add(fullName);
          String rewritten = applyEnumNameRewrite(fullName);
          if (!rewritten.equals(fullName)) {
            enumMap = new HashMap<>(enumMap);
            enumMap.put("overrideFullName", rewritten);
          }
          allEnums.add(enumMap);
        }
      }
    }

    for (var _enum : allEnums) {
      buf.append(enumTemplate.apply(_enum));
    }

    return buf;
  }

  public String getCols() {
    StringJoiner buf = new StringJoiner("\n");
    String type = "";
    List<Attribute> attributes = activeResource.getSortedResourceAttributes();
    for (Attribute a : attributes) {
      if (a.isDeprecated()) {
        buf.add("\t//Deprecated: this field is deprecated");
      }
      if (a.isEnumAttribute()) {
        if (a.isListOfEnum()) {
          type = "[]" + Constants.ENUM_WITH_DELIMITER + getListOfEnumTypeForAttribute(a);
        } else if (a.isGlobalEnumAttribute()) {
          // For global enums, use the global type name from the spec
          type = getGlobalEnumTypeName(a);
        } else if (a.isGenSeparate()) {
          type = resolveResourceEnumTypeName(activeResource.name, a.name);
        } else {
          type = resolveResourceEnumTypeName(activeResource.name, a.name);
        }
        buf.add("\t" + String.join(delimiter, toCamelCase(a.name), type, getJsonVal(a, true)));
      } else {
        if (a.isSubResource() && a.subResourceName() != null) {
          if (a.isListSubResourceAttribute() && !a.isDependentAttribute()) {
            buf.add(
                "\t"
                    + String.join(
                        delimiter,
                        toCamelCase(a.name),
                        dataType(a.schema, a.name),
                        getJsonVal(a, true)));
          } else {
            buf.add(
                "\t"
                    + String.join(
                        delimiter,
                        toCamelCase(a.name),
                        dataType(a.schema, a.subResourceName()),
                        getJsonVal(a, true)));
          }
        } else {
          buf.add(
              "\t"
                  + String.join(
                      delimiter,
                      toCamelCase(a.name),
                      dataType(a.schema, a.name),
                      getJsonVal(a, true)));
        }
      }
    }
    if (activeResource.isCustomFieldSupported())
      buf.add("\t" + String.join(delimiter, "CustomFields", "*CustomFields", "`json:\"-\"`"));
    if (activeResource.name.equals("Customer"))
      buf.add(
          "\t"
              + String.join(
                  delimiter, "Consents", Constants.MAP_STRING_INTERFACE, "`json:\"consents\"`"));
    buf.add("\t" + String.join(delimiter, "Object", Constants.STRING_TYPE, "`json:\"object\"`"));

    return formatUsingDelimiter(buf.toString());
  }

  private String getListOfEnumTypeForAttribute(Attribute a) {
    if (a.isExternalEnum() || a.isGenSeparate()) {
      return (String) a.getSchema().getItems().getExtensions().get(SDK_ENUM_API_NAME);
    }
    return activeResource.name + CaseFormat.LOWER_UNDERSCORE.to(CaseFormat.UPPER_CAMEL, a.name);
  }

  public String getSubResourceCols(Resource subResource) {
    String type = "";
    StringJoiner buf = new StringJoiner("\n");
    List<Attribute> attributes =
        subResource.attributes().stream().filter(Attribute::isNotHiddenAttribute).toList();
    for (Attribute attribute : attributes) {
      if (attribute.isDeprecated()) {
        buf.add("\t//Deprecated: this field is deprecated");
      }
      if (attribute.isEnumAttribute()) {
        if (attribute.isGlobalEnumAttribute()) {
          // For global enums, use the global type name from the spec
          type = getGlobalEnumTypeName(attribute);
        } else if (attribute.isGenSeparate()) {
          type =
              applyEnumNameRewrite(
                  activeResource.name
                      + singularize(subResource.name)
                      + toCamelCase(attribute.name));
        } else if (attribute.isDependentAttribute()) {
          type = toCamelCase(attribute.name);
        } else if (attribute.isExternalEnum()) {
          type =
              applyEnumNameRewrite(
                  activeResource.name
                      + singularize(subResource.name)
                      + toCamelCase(attribute.name));
        } else {
          type =
              applyEnumNameRewrite(
                  activeResource.name
                      + singularize(subResource.name)
                      + toCamelCase(attribute.name));
        }
        // Patch to match cb-app based enum naming
        // type =
        // switch (type) {
        // case "creditNoteEnum.TxnStatus",
        // "invoiceEnum.TxnStatus",
        // "transactionEnum.TxnStatus" ->
        // "transactionEnum.Status";
        // case "invoiceEnum.CnReasonCode", "transactionEnum.CnReasonCode" ->
        // "creditNoteEnum.ReasonCode";
        // case "invoiceEnum.CnStatus", "transactionEnum.CnStatus" ->
        // "creditNoteEnum.Status";
        // case "creditNoteEnum.InvoiceStatus", "transactionEnum.InvoiceStatus" ->
        // "invoiceEnum.Status";
        // case "orderEnum.LinkedCreditNoteType" ->
        // "orderEnum.OrderLineItemLinkedCreditType";
        // case "orderEnum.LinkedCreditNoteStatus" ->
        // "orderEnum.OrderLineItemLinkedCreditStatus";
        // case "discountEnum.EntityType" -> "invoiceEnum.DiscountEntityType";
        // case "omnichannelSubscriptionEnum.OmnichannelTransactionType" ->
        // "omnichannelSubscriptionEnum.InitialPurchaseTransactionType";
        // default -> type;
        // };
        // if (Set.of("QuotedSubscription", "Subscription",
        // "Gift").contains(activeResource.name)
        // && Set.of("SubscriptionItems", "GiftTimelines").contains(subResource.name)) {

        // type =
        // switch (activeResource.name) {
        // case "QuotedSubscription" ->
        // type.replace(
        // "enum.BillingPeriodUnit", "quotedSubscriptionEnum.BillingPeriodUnit")
        // .replace("enum.Status", "giftEnum.Status");
        // case "Subscription" ->
        // type.replace("enum.BillingPeriodUnit", "subscriptionEnum.BillingPeriodUnit")
        // .replace("enum.Status", "giftEnum.Status");
        // case "Gift" -> type.replace("enum.Status", "giftEnum.Status");
        // default -> type;
        // };
        // }
        // addEnumImport(type);
        // if (type.startsWith(getCamelClazName(activeResource.name) +
        // Constants.ENUM_DOT)) {
        // type = type.replace(getCamelClazName(activeResource.name) +
        // Constants.ENUM_DOT, "");
        // }
        buf.add(
            "\t"
                + String.join(
                    delimiter, toCamelCase(attribute.name), type, getJsonVal(attribute, true)));
      } else if (attribute.isSubResource()) {
        buf.add(
            "\t"
                + String.join(
                    delimiter,
                    toCamelCase(attribute.name),
                    dataType(attribute.schema, attribute.name),
                    getJsonVal(attribute, true)));
      } else {
        buf.add(
            "\t"
                + String.join(
                    delimiter,
                    toCamelCase(attribute.name),
                    dataType(attribute.schema, attribute.name),
                    getJsonVal(attribute, true)));
      }
    }
    buf.add("\t" + String.join(delimiter, "Object", Constants.STRING_TYPE, "`json:\"object\"`"));
    return formatUsingDelimiter(buf.toString());
  }

  private String enumTypeCustomLogic(String colsRetType) {
    if (colsRetType != null) {
      colsRetType = colsRetType.replace("enum.TxnStatus", "transactionEnum.Status");
      colsRetType = colsRetType.replace("enum.InvoiceStatus", "invoiceEnum.Status");
      colsRetType = colsRetType.replace("enum.CnReasonCode", "creditNoteEnum.ReasonCode");
      colsRetType = colsRetType.replace("enum.CnStatus", "creditNoteEnum.Status");
      colsRetType =
          colsRetType.replace("enum.PaymentMethodType", "paymentIntentEnum.PaymentMethodType");
    }
    return colsRetType;
  }

  public String dataType(Schema schema, String attributeName) {
    if (schema instanceof StringSchema
        || schema instanceof EmailSchema
        || schema instanceof PasswordSchema) {
      return Constants.STRING_TYPE;
    }
    if (schema.getExtensions() != null
        && schema.getExtensions().get(IS_MONEY_COLUMN) != null
        && schema.getExtensions().get(IS_MONEY_COLUMN).equals("true")) {
      return Constants.INT_SIXTY_FOUR;
    }
    if (schema instanceof NumberSchema || schema instanceof IntegerSchema) {
      if (schema.getType().equals("integer")) {
        if (schema.getFormat().equals(Constants.INT_THIRTY_TWO)) {
          return Constants.INT_THIRTY_TWO;
        } else if (schema.getFormat().equals(Constants.INT_SIXTY_FOUR)
            || schema.getFormat().equals(Constants.UNIX_TIME)) {
          return Constants.INT_SIXTY_FOUR;
        }
      }
      if (schema.getType().equals("number")
          && (schema.getFormat().equals("decimal") || schema.getFormat().equals("double"))) {
        return "float64";
      }

      return Constants.INT_THIRTY_TWO;
    }
    if (schema instanceof BooleanSchema) {
      return "bool";
    }
    if (schema instanceof ObjectSchema
        && GenUtil.hasAdditionalProperties(schema)
        && !attributeName.equals(SORT_BY)) {
      return Constants.JSON_RAW_MESSAGE;
    }
    if (schema instanceof ArraySchema
        && schema.getItems() != null
        && schema.getItems().getType() == null) {
      return Constants.JSON_RAW_MESSAGE;
    }

    if (isListOfSubResourceSchema(schema)) {
      // Check if it's a dependent/external resource (defined in its own file)
      if (isDependedAttribute(schema) || isGobalResourceReference(schema)) {
        // Use x-cb-sub-resource-name if available for global resource references
        String subResName = subResourceName(schema);
        if (subResName != null) {
          return "[]*" + toCamelCase(subResName);
        }
        return "[]*" + toCamelCase(singularize(attributeName));
      }
      // Local sub-resource - include the resource prefix
      return "[]*" + activeResource.name + toCamelCase(singularize(attributeName));
    }
    if (isSubResourceSchema(schema)) {
      // Check if it's a dependent/external resource (defined in its own file)
      if (isDependedAttribute(schema) || isGobalResourceReference(schema)) {
        // Use x-cb-sub-resource-name if available for global resource references
        String subResName = subResourceName(schema);
        if (subResName != null) {
          return "*" + toCamelCase(subResName);
        }
        return "*" + toCamelCase(attributeName);
      }
      // Local sub-resource - include the resource prefix
      return "*" + activeResource.name + toCamelCase(attributeName);
    }
    if (schema.getItems() != null
        && dataType(schema.getItems(), attributeName).equals(Constants.STRING_TYPE)) {
      return "[]string";
    }
    if (schema instanceof ObjectSchema) {
      if (attributeName.equals(Constants.SORT_BY)) {
        return "SortFilter";
      }
      return filterType(schema);
    }
    return "unknown";
  }

  public String dataType(Schema schema) {
    if (schema instanceof StringSchema
        || schema instanceof EmailSchema
        || schema instanceof PasswordSchema) {
      return Constants.STRING_TYPE;
    }
    if (schema.getExtensions() != null
        && schema.getExtensions().get(IS_MONEY_COLUMN) != null
        && schema.getExtensions().get(IS_MONEY_COLUMN).equals("true")) {
      return Constants.INT_SIXTY_FOUR;
    }
    if (schema instanceof NumberSchema || schema instanceof IntegerSchema) {
      if (schema.getType().equals("integer")) {
        if (schema.getFormat().equals(Constants.INT_THIRTY_TWO)) {
          return Constants.INT_THIRTY_TWO;
        } else if (schema.getFormat().equals(Constants.INT_SIXTY_FOUR)
            || schema.getFormat().equals(Constants.UNIX_TIME)) {
          return Constants.INT_SIXTY_FOUR;
        }
      }
      if (schema.getType().equals("number")
          && (schema.getFormat().equals("decimal") || schema.getFormat().equals("double"))) {
        return "float64";
      }

      return Constants.INT_THIRTY_TWO;
    }
    if (schema instanceof BooleanSchema) {
      return "bool";
    }
    if (schema instanceof ObjectSchema && GenUtil.hasAdditionalProperties(schema)) {
      return Constants.JSON_RAW_MESSAGE;
    }
    if (schema instanceof ArraySchema
        && schema.getItems() != null
        && schema.getItems().getType() == null) {
      return "[]map[string]interface{}";
    }
    return "unknown";
  }

  private String subResourceName(Schema schema) {
    if (schema.getExtensions() != null && schema.getExtensions().get(SUB_RESOURCE_NAME) != null) {
      return (String) schema.getExtensions().get(SUB_RESOURCE_NAME);
    }
    if (schema.getItems() != null
        && schema.getItems().getExtensions() != null
        && schema.getItems().getExtensions().get(SUB_RESOURCE_NAME) != null) {
      return (String) schema.getItems().getExtensions().get(SUB_RESOURCE_NAME);
    }
    return null;
  }

  private String getGoType(Schema schema, String attributeName) {
    String type = "";
    if (isMoneyColumn(schema)) {
      type = "*int64";
    } else if (schema instanceof StringSchema
        || schema instanceof EmailSchema
        || schema instanceof PasswordSchema) {
      type = Constants.STRING_TYPE;
    } else if (schema instanceof NumberSchema || schema instanceof IntegerSchema) {
      if (schema.getType().equals("integer")) {

        if (schema.getFormat().equals(Constants.INT_THIRTY_TWO)) {
          return "*int32";
        } else if (schema.getFormat().equals(Constants.INT_SIXTY_FOUR)
            || schema.getFormat().equals(Constants.UNIX_TIME)) {
          return "*int64";
        }
      }
      if (schema.getType().equals("number")
          && (schema.getFormat().equals("decimal") || schema.getFormat().equals("double"))) {
        return "*float64";
      }

      return Constants.INT_THIRTY_TWO;
    } else if (schema instanceof BooleanSchema) {
      type = "*bool";
    } else if (schema instanceof ObjectSchema && GenUtil.hasAdditionalProperties(schema)) {
      type = Constants.MAP_STRING_INTERFACE;
    } else if (schema instanceof ArraySchema
        && schema.getItems() != null
        && schema.getItems().getType() == null) {
      // Schemaless arrays (items: {} / items: {example:null}) contain arbitrary JSON objects.
      // The v4 runtime's serializeValue correctly JSON-encodes []map[string]interface{} as a
      // single form field (via isSliceMapStringInterface check), whereas []interface{} falls
      // through to serializeSlice which sends indexed form params that the mock server rejects.
      type = "[]map[string]interface{}";
    } else if (isListOfSubResourceSchema(schema)) {
      type = "[]*" + toCamelCase(singularize(attributeName));
    } else if (isSubResourceSchema(schema)) {
      type = "*" + toCamelCase(attributeName);
    } else if (schema.getItems() != null
        && dataType(schema.getItems(), attributeName).equals(Constants.STRING_TYPE)) {
      type = "[]string";
    } else if (attributeName.contains("exemption_details")) {
      type = "[]map[string]interface{}";
    }
    return type;
  }

  private String filterType(Schema schema) {
    if (schema.getExtensions() != null && schema.getExtensions().get(SDK_FILTER_NAME) != null) {
      return (String) schema.getExtensions().get(SDK_FILTER_NAME);
    }
    Optional<Schema> filterSch = schema.getProperties().values().stream().findFirst();
    if (filterSch.isEmpty()) return null;
    Schema filterSchema = filterSch.get();
    if (filterSchema.getEnum() != null) {
      if (filterSchema.getFormat() != null && filterSchema.getFormat().equals("boolean")) {
        return "BooleanFilter";
      }
      return "EnumFilter";
    }
    if (filterSchema instanceof StringSchema) {
      if (filterSchema.getFormat() != null) {
        if (filterSchema.getFormat().equals(Constants.UNIX_TIME)) {
          return "TimestampFilter";
        }
        return "NumberFilter";
      }
      return "StringFilter";
    }
    return "unknown";
  }

  private FileOp generateResultFile(String outputDirectory, List<Resource> resources)
      throws IOException {
    Map<String, Object> templateParams = this.resourceResponses(resources);
    // ObjectMapper mapper = new
    // ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    Template resultTemplate = this.getTemplateContent("result");
    return new FileOp.WriteString(
        outputDirectory, "result.go", resultTemplate.apply(templateParams));
  }

  public boolean isDependedAttribute(Schema schema) {
    return schema.getExtensions() != null
        && schema.getExtensions().get(IS_DEPENDENT_ATTRIBUTE) != null
        && ((boolean) schema.getExtensions().get(IS_DEPENDENT_ATTRIBUTE));
  }

  public boolean isGobalResourceReference(Schema schema) {
    if (schema instanceof io.swagger.v3.oas.models.media.ArraySchema && schema.getItems() != null) {
      schema = schema.getItems();
    }
    return schema.getExtensions() != null
        && schema.getExtensions().get(IS_GLOBAL_RESOURCE_REFERENCE) != null
        && ((boolean) schema.getExtensions().get(IS_GLOBAL_RESOURCE_REFERENCE));
  }

  public boolean schemaNamespaceIsLocal(Schema schema) {
    return !isDependedAttribute(schema) && !isGobalResourceReference(schema);
  }

  @Override
  public boolean cleanDirectoryBeforeGenerate() {
    return false;
  }

  // -o chargebee-go
  @Override
  protected int sdkRootDepthFromOutputDirectory() {
    return 0;
  }
}
