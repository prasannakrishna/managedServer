package in.commart.keycloak.firebase;

import org.keycloak.Config;
import org.keycloak.authentication.Authenticator;
import org.keycloak.authentication.AuthenticatorFactory;
import org.keycloak.models.AuthenticationExecutionModel.Requirement;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.provider.ProviderConfigProperty;
import org.keycloak.provider.ProviderConfigurationBuilder;

import java.util.List;

public class FirebasePhoneAuthenticatorFactory implements AuthenticatorFactory {

    public static final String PROVIDER_ID = "commart-firebase-phone-direct-grant";
    static final String PROJECT_ID = "projectId";
    static final String COUNTRY_CODE = "defaultCountryCode";

    private static final List<ProviderConfigProperty> CONFIG = ProviderConfigurationBuilder.create()
            .property().name(PROJECT_ID).label("Firebase project id")
            .helpText("Project the ID token must belong to, for example commart-99e4b. "
                    + "Falls back to env COMMART_FIREBASE_PROJECT_ID.")
            .type(ProviderConfigProperty.STRING_TYPE).add()
            .property().name(COUNTRY_CODE).label("Default country code")
            .helpText("Used to also match mobile numbers stored without a country code. Default +91.")
            .type(ProviderConfigProperty.STRING_TYPE).defaultValue("+91").add()
            .build();

    private FirebasePhoneAuthenticator authenticator;

    @Override
    public void init(Config.Scope config) {
        // COMMART_FIREBASE_CERTS_URL lets tests point at a local key server; production uses Google's URL.
        authenticator = new FirebasePhoneAuthenticator(new GoogleKeySource(System.getenv("COMMART_FIREBASE_CERTS_URL")));
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) { }

    @Override
    public Authenticator create(KeycloakSession session) {
        return authenticator;
    }

    @Override
    public void close() { }

    @Override
    public String getId() { return PROVIDER_ID; }

    @Override
    public String getDisplayType() { return "Commart Firebase phone token (direct grant)"; }

    @Override
    public String getReferenceCategory() { return "firebase-phone"; }

    @Override
    public boolean isConfigurable() { return true; }

    @Override
    public Requirement[] getRequirementChoices() {
        return new Requirement[]{Requirement.REQUIRED, Requirement.DISABLED};
    }

    @Override
    public boolean isUserSetupAllowed() { return false; }

    @Override
    public String getHelpText() {
        return "Signs in the user whose mobileNumber matches the phone number in a verified Firebase phone-auth ID token.";
    }

    @Override
    public List<ProviderConfigProperty> getConfigProperties() { return CONFIG; }
}
