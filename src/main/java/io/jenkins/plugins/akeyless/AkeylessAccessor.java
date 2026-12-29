package io.jenkins.plugins.akeyless;

import com.cloudbees.plugins.credentials.CredentialsMatchers;
import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.CredentialsUnavailableException;
import com.cloudbees.plugins.credentials.matchers.IdMatcher;
import com.google.gson.Gson;
import com.google.gson.internal.LinkedTreeMap;
import hudson.EnvVars;
import hudson.ExtensionList;
import hudson.model.Run;
import hudson.security.ACL;
import io.akeyless.client.ApiClient;
import io.akeyless.client.ApiException;
import io.akeyless.client.api.V2Api;
import io.akeyless.client.model.*;
import io.jenkins.plugins.akeyless.cloudid.CloudIdProvider;
import io.jenkins.plugins.akeyless.cloudid.CloudProviderFactory;
import io.jenkins.plugins.akeyless.configuration.AkeylessConfigResolver;
import io.jenkins.plugins.akeyless.configuration.AkeylessConfiguration;
import io.jenkins.plugins.akeyless.credentials.AkeylessCredential;
import io.jenkins.plugins.akeyless.credentials.CredentialsPayload;
import io.jenkins.plugins.akeyless.model.*;
import java.io.PrintStream;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.util.*;
import javax.annotation.Nonnull;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.text.StringEscapeUtils;

/**
 * @author alexeydolgopyatov
 */
public class AkeylessAccessor implements Serializable {
    private static final long serialVersionUID = 1L;
    private transient V2Api api;
    private final AkeylessCredential credential;
    public static final String DATA_KEY = "data";
    static final int DEFAULT_TIMEOUT_SECONDS = 60;
    static final int MAX_TIMEOUT_SECONDS = 300;
    private static final Gson gson = new Gson();

    public AkeylessAccessor(V2Api api, AkeylessCredential credential) {
        this.api = api;
        this.credential = credential;
    }

    public V2Api getApi() {
        return api;
    }

    public static Map<String, String> retrieveSecrets(
            Run<?, ?> run,
            PrintStream logger,
            EnvVars envVars,
            AkeylessAccessor accessor,
            AkeylessConfiguration configuration,
            List<AkeylessSecret> akeylessSecrets,
            List<AkeylessPKIIssuer> akeylessPKIIssuers,
            List<AkeylessSSHIssuer> akeylessSSHIssuers) {
        Map<String, String> secrets = new HashMap<>();
        AkeylessConfiguration config = pullAndMergeConfiguration(run, configuration);
        String url = config.getAkeylessUrl();

        if (StringUtils.isBlank(url)) {
            throw new AkeylessPluginException(
                    "The Akeyless url was not configured - please specify the Akeyless url to use.");
        }
        AkeylessCredential credential = config.getAkeylessCredential();
        if (credential == null) {
            credential = retrieveAkeylessCredentials(run, config);
        }
        if (credential == null) {
            throw new AkeylessPluginException("Failed to retrieve Akeyless credential");
        }

        // A client per build: the SDK's shared default client would let concurrent builds overwrite each other's
        // URL, SSL and timeout settings.
        ApiClient client = new ApiClient();
        client.setBasePath(url);
        client.setVerifyingSsl(!config.getSkipSslVerification());
        int timeoutMillis = timeoutMillis(config.getTimeout());
        if (config.getTimeout() != null && config.getTimeout() > MAX_TIMEOUT_SECONDS) {
            logger.printf(
                    "Akeyless: the configured timeout of %d seconds is above the maximum, using %d seconds.%n",
                    config.getTimeout(), MAX_TIMEOUT_SECONDS);
        }
        client.setConnectTimeout(timeoutMillis);
        client.setReadTimeout(timeoutMillis);
        client.setWriteTimeout(timeoutMillis);
        V2Api api = new V2Api(client);
        accessor = new AkeylessAccessor(api, credential);

        String token = authenticate(api, credential.getCredentialsPayload());
        fillObjectValues(logger, envVars, accessor, token, akeylessSecrets, secrets);
        fillObjectValues(logger, envVars, accessor, token, akeylessPKIIssuers, secrets);
        fillObjectValues(logger, envVars, accessor, token, akeylessSSHIssuers, secrets);
        return secrets;
    }

    /** @return the token from the payload when it already has one, otherwise a fresh one from the auth call. */
    static String authenticate(V2Api api, CredentialsPayload payload) {
        String token = payload.getToken() == null ? null : payload.getToken().getPlainText();
        try {
            if (token == null || token.isEmpty()) {
                Auth auth = payload.getAuth();
                if (payload.isCloudIdNeeded()) {
                    CloudIdProvider idProvider = CloudProviderFactory.getCloudIdProvider(auth.getAccessType());
                    auth.setCloudId(idProvider.getCloudId());
                }
                // Lenient on purpose: the SDK's typed AuthOutput rejects fields it does not know yet.
                token = LenientItems.authToken(api, auth);
                if (token == null || token.isEmpty()) {
                    throw new ApiException("The Akeyless auth response did not contain a token");
                }
            }
            return token;
        } catch (ApiException e) {
            throw new AkeylessPluginException("Authentication failed: " + apiErrorDetail(e), e);
        } catch (Exception e) {
            throw new AkeylessPluginException("Authentication failed.", e);
        }
    }

    public static void fillObjectValues(
            PrintStream logger,
            EnvVars envVars,
            AkeylessAccessor accessor,
            String token,
            List<? extends AkeylessSecretBase> akeylessSecrets,
            Map<String, String> secrets) {
        if (secrets == null) {
            throw new AkeylessPluginException("Akeyless secrets holder should be initialized.");
        }
        if (akeylessSecrets == null || akeylessSecrets.isEmpty()) {
            return;
        }
        for (AkeylessSecretBase akeylessSecret : akeylessSecrets) {
            String path = envVars.expand(akeylessSecret.getPath());
            logger.printf("Retrieving secret: %s%n", path);

            Map<String, Object> values = accessor.getSecret(token, akeylessSecret);
            // static secret can be flat String in non JSON format
            Object tempVal = values.get(path);
            if (tempVal instanceof String) {
                tempVal = StringEscapeUtils.escapeJava(tempVal.toString());
                String newVal = "{\"data\": \"" + tempVal + "\"}";
                tempVal = gson.fromJson(JSONObject.fromObject(newVal).toString(), LinkedTreeMap.class);
            }
            Map<String, Object> innerValues = fillDataValues((LinkedTreeMap) tempVal, values);
            for (AkeylessSecretValue value : akeylessSecret.getSecretValues()) {
                String key = value.getSecretKey();
                Object secret = innerValues.get(key);
                if (secret == null && value.getIsRequired()) {
                    throw new AkeylessPluginException(missingValueMessage(path, key, innerValues));
                }
                if (secret != null) {
                    secrets.put(value.getEnvVar(), secret.toString());
                }
            }
            logger.printf("Retrieving secret: %s -- SUCCESS.%n", path);
        }
    }

    /**
     * The "Timeout" setting is in seconds (default 60, at most {@value #MAX_TIMEOUT_SECONDS}) while the SDK
     * expects milliseconds. Empty or non-positive values fall back to the default.
     */
    static int timeoutMillis(Integer timeoutSeconds) {
        int seconds = timeoutSeconds == null || timeoutSeconds <= 0 ? DEFAULT_TIMEOUT_SECONDS : timeoutSeconds;
        return Math.min(seconds, MAX_TIMEOUT_SECONDS) * 1000;
    }

    /**
     * Describes an {@link ApiException} for the build log. The response body is empty when the request never got a
     * proper HTTP answer (connection refused, DNS or TLS failure, timeout), so fall back to the exception message,
     * which then carries the underlying reason.
     */
    static String apiErrorDetail(ApiException e) {
        String body = e.getResponseBody();
        if (body != null && !body.isBlank()) {
            return body;
        }
        if (e.getCode() == 0) {
            // the SDK wraps the real failure (e.g. SocketTimeoutException) as the cause
            String message = e.getCause() != null ? e.getCause().toString() : e.getMessage();
            return (message == null || message.isBlank() ? "no response from Akeyless" : message)
                    + ". Check that the Akeyless Gateway URL is correct and reachable from the Jenkins controller"
                    + " (and the SSL setting, if it uses a self-signed certificate).";
        }
        // the SDK message for HTTP errors is a verbose multi-line dump, the status code is what matters here
        return "HTTP " + e.getCode() + " with an empty response from Akeyless.";
    }

    /**
     * Builds a user-facing message for a required value that could not be resolved. Only key names are listed,
     * never secret values.
     */
    static String missingValueMessage(String path, String key, Map<String, Object> availableValues) {
        if (key == null) {
            return "The Key Name for secret " + path + " is empty. Set it to a field of the secret"
                    + availableKeysHint(availableValues) + ", or to 'data' to fetch the full value.";
        }
        return "Key '" + key + "' was not found in secret " + path + availableKeysHint(availableValues)
                + ". Check the Key Name and the secret type in Akeyless.";
    }

    private static String availableKeysHint(Map<String, Object> availableValues) {
        if (availableValues == null || availableValues.isEmpty()) {
            return "";
        }
        return " (available keys: " + new TreeSet<>(availableValues.keySet()) + ")";
    }

    private static Map<String, Object> fillDataValues(LinkedTreeMap innerValues, Map<String, Object> values) {
        if (innerValues == null) {
            innerValues = (LinkedTreeMap) values.get("value");
            if (innerValues == null) {
                innerValues = new LinkedTreeMap<>();
                innerValues.putAll(values);
            }
        }
        if (innerValues.get(DATA_KEY) == null) {
            innerValues.put(DATA_KEY, JSONObject.fromObject(innerValues).toString());
        }
        return innerValues;
    }

    public static AkeylessCredential retrieveAkeylessCredentials(Run build, AkeylessConfiguration config) {
        if (Jenkins.getInstanceOrNull() != null) {
            String id = config.getAkeylessCredentialId();
            if (StringUtils.isEmpty(id)) {
                throw new AkeylessPluginException(
                        "The credential id was not configured - please specify the credentials to use.");
            }
            List<AkeylessCredential> credentials = CredentialsProvider.lookupCredentials(
                    AkeylessCredential.class, build.getParent(), ACL.SYSTEM, Collections.emptyList());
            AkeylessCredential credential = CredentialsMatchers.firstOrNull(credentials, new IdMatcher(id));

            if (credential == null) {
                throw new CredentialsUnavailableException(id);
            }

            return credential;
        }

        return null;
    }

    public static AkeylessConfiguration pullAndMergeConfiguration(
            Run<?, ?> build, AkeylessConfiguration buildConfiguration) {
        AkeylessConfiguration configuration = buildConfiguration;
        for (AkeylessConfigResolver resolver : ExtensionList.lookup(AkeylessConfigResolver.class)) {
            if (configuration != null) {
                configuration = configuration.mergeWithParent(resolver.forJob(build.getParent()));
            } else {
                configuration = resolver.forJob(build.getParent());
            }
        }
        if (configuration == null) {
            throw new AkeylessPluginException("No configuration found - please configure the Akeyless Plugin.");
        }
        return configuration;
    }

    public Map<String, Object> getSecret(String token, AkeylessSecretBase akeylessSecret) {
        DescribeItem describeItem = new DescribeItem();
        describeItem.setToken(token);
        describeItem.setName(akeylessSecret.getPath());
        String type = null;
        try {
            // Lenient on purpose: the SDK's typed Item rejects fields it does not know yet.
            LenientItems.ItemSummary item = LenientItems.describeItem(getApi(), describeItem);
            type = item == null ? null : item.getItemType();
        } catch (ApiException e) {
            throw new AkeylessPluginException("Failed to describe item: " + apiErrorDetail(e), e);
        }
        if (type == null) {
            throw new AkeylessPluginException(
                    "Could not determine the item type of " + akeylessSecret.getPath() + " in Akeyless.");
        }
        try {
            switch (type) {
                case "STATIC_SECRET":
                    GetSecretValue body = new GetSecretValue();
                    body.setToken(token);
                    body.json(true);
                    List<String> paths = Collections.singletonList(akeylessSecret.getPath());
                    body.names(paths);
                    body.setPrettyPrint(true);
                    return getApi().getSecretValue(body);
                case "DYNAMIC_SECRET":
                    GetDynamicSecretValue dbody = new GetDynamicSecretValue();
                    dbody.setToken(token);
                    dbody.json(true);
                    dbody.setName(akeylessSecret.getPath());
                    return getApi().getDynamicSecretValue(dbody);
                case "ROTATED_SECRET":
                    GetRotatedSecretValue rbody = new GetRotatedSecretValue();
                    rbody.setToken(token);
                    rbody.json(true);
                    rbody.setNames(akeylessSecret.getPath());
                    return getApi().getRotatedSecretValue(rbody);
                case "CERTIFICATE":
                    GetCertificateValue cbody = new GetCertificateValue();
                    cbody.setToken(token);
                    cbody.json(true);
                    cbody.setName(akeylessSecret.getPath());
                    GetCertificateValueOutput out = LenientItems.getCertificateValue(getApi(), cbody);
                    return gson.fromJson(JSONObject.fromObject(out).toString(), LinkedTreeMap.class);
                case "SSH_CERT_ISSUER":
                    GetSSHCertificate sshCertificate = getSSHCertificateBody(token, (AkeylessSSHIssuer) akeylessSecret);
                    Map<String, String> forJson = new LinkedTreeMap<>();
                    forJson.put("data", LenientItems.getSSHCertificateData(getApi(), sshCertificate));
                    return gson.fromJson(JSONObject.fromObject(forJson).toString(), LinkedTreeMap.class);
                case "PKI_CERT_ISSUER":
                    GetPKICertificate pkiCertificate = getPKICertificateBody(token, (AkeylessPKIIssuer) akeylessSecret);
                    forJson = new LinkedTreeMap<>();
                    forJson.put("data", LenientItems.getPKICertificateData(getApi(), pkiCertificate));
                    return gson.fromJson(JSONObject.fromObject(forJson).toString(), LinkedTreeMap.class);
                default:
                    throw new AkeylessPluginException("Wrong or not supported item type: " + type);
            }

        } catch (ApiException e) {
            throw new AkeylessPluginException("Failed to retrieve secret: " + apiErrorDetail(e), e);
        }
    }

    @Nonnull
    private GetSSHCertificate getSSHCertificateBody(String token, AkeylessSSHIssuer sshIssuer) {
        GetSSHCertificate sshCertificate = new GetSSHCertificate();
        sshCertificate.setToken(token);
        sshCertificate.setJson(true);
        sshCertificate.setCertIssuerName(sshIssuer.getPath());
        sshCertificate.setPublicKeyData(sshIssuer.getPublicKey());
        sshCertificate.setCertUsername(sshIssuer.getCertUserName());
        sshCertificate.setTtl(sshIssuer.getTtl());
        return sshCertificate;
    }

    @Nonnull
    private GetPKICertificate getPKICertificateBody(String token, AkeylessPKIIssuer pkiIssuer) {
        GetPKICertificate pkiCertificate = new GetPKICertificate();
        pkiCertificate.certIssuerName(pkiIssuer.getPath());
        pkiCertificate.setToken(token);
        pkiCertificate.setTtl(Long.toString(pkiIssuer.getTtl()));
        pkiCertificate.setJson(true);
        pkiCertificate.setCsrDataBase64(pkiIssuer.getCsrBase64());
        pkiCertificate.setKeyDataBase64(
                Base64.getEncoder().encodeToString(pkiIssuer.getPublicKey().getBytes(StandardCharsets.UTF_8)));
        return pkiCertificate;
    }
}
