package com.aks.insertaffiliateandroid;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;

import com.android.installreferrer.api.InstallReferrerClient;
import com.android.installreferrer.api.InstallReferrerStateListener;
import com.android.installreferrer.api.ReferrerDetails;
import com.google.gson.JsonObject;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.OkHttpClient;
import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.Response;
import retrofit2.Retrofit;
import retrofit2.converter.gson.GsonConverterFactory;
import retrofit2.converter.scalars.ScalarsConverterFactory;

public class InsertAffiliateManager {
    private final Context context;
    private static String companyCode;
    private String message = null;
    private static String responseMessage = null;
    private static boolean verboseLogging = false;
    private static boolean insertLinks = false;
    private static long affiliateAttributionActiveTime = 0; // Time in seconds for affiliate attribution to remain active (0 = no timeout)
    private static boolean preventAffiliateTransfer = false; // When true, prevents new affiliates from overwriting existing attribution
    private static Context appContext; // Application context from init, used for in-app referral token storage

    // Source types for affiliate association tracking
    public enum AffiliateAssociationSource {
        DEEP_LINK_ANDROID("deep_link_android"),      // Android deep link with ?insertAffiliate= param
        INSTALL_REFERRER("install_referrer"),        // Android Play Store install referrer
        SHORT_CODE_MANUAL("short_code_manual"),      // Developer called setShortCode()
        REFERRING_LINK("referring_link"),            // Developer called setInsertAffiliateIdentifier()
        APP_LINK("app_link");                       // Android App Link (https://insertaffiliate.link/companycode/shortcode)

        private final String value;

        AffiliateAssociationSource(String value) {
            this.value = value;
        }

        public String getValue() {
            return value;
        }
    }
    
    // Thread-safe callback mechanism
    private static final ExecutorService callbackExecutor = Executors.newSingleThreadExecutor();
    private static volatile InsertAffiliateIdentifierChangeCallback identifierChangeCallback;

    public InsertAffiliateManager(Context context) {
        this.context = context;
    }

    // MARK: init with default
    public static void init(Activity activity, String code){
        init(activity, code, false, false);
    }
    
    // MARK: init with timeout
    public static void init(Activity activity, String code, long affiliateAttributionActiveTimeSeconds){
        init(activity, code, false, false, affiliateAttributionActiveTimeSeconds);
    }
    
    // MARK: init with logging and timeout
    public static void init(Activity activity, String code, boolean enableVerboseLogging, long affiliateAttributionActiveTimeSeconds){
        init(activity, code, enableVerboseLogging, false, affiliateAttributionActiveTimeSeconds);
    }
    
    public static void init(
        Activity activity,
        String code,
        boolean enableVerboseLogging,
        boolean enableInsertLinks // When set to true, the SDK will add trigger additional setup for deep links and universal links. If you are using an external provider for deep links, ensure this is set to false.

    ){
        init(activity, code, enableVerboseLogging, enableInsertLinks, 0);
    }
    
    public static void init(
        Activity activity,
        String code,
        boolean enableVerboseLogging,
        boolean enableInsertLinks, // When set to true, the SDK will add trigger additional setup for deep links and universal links. If you are using an external provider for deep links, ensure this is set to false.
        long affiliateAttributionActiveTimeSeconds // Time in seconds for affiliate attribution to remain active (0 = no timeout)
    ){
        init(activity, code, enableVerboseLogging, enableInsertLinks, affiliateAttributionActiveTimeSeconds, false);
    }

    public static void init(
        Activity activity,
        String code,
        boolean enableVerboseLogging,
        boolean enableInsertLinks, // When set to true, the SDK will add trigger additional setup for deep links and universal links. If you are using an external provider for deep links, ensure this is set to false.
        long affiliateAttributionActiveTimeSeconds, // Time in seconds for affiliate attribution to remain active (0 = no timeout)
        boolean preventAffiliateTransferParam // When true, prevents new affiliates from overwriting existing attribution
    ){
        verboseLogging = enableVerboseLogging;
        insertLinks = enableInsertLinks;
        affiliateAttributionActiveTime = affiliateAttributionActiveTimeSeconds;
        preventAffiliateTransfer = preventAffiliateTransferParam;

        if (verboseLogging) {
            Log.i("InsertAffiliate TAG", "[Insert Affiliate] [VERBOSE] Starting SDK initialization...");
            Log.i("InsertAffiliate TAG", "[Insert Affiliate] [VERBOSE] Company code provided: " + (code != null && !code.isEmpty() ? "Yes" : "No"));
            Log.i("InsertAffiliate TAG", "[Insert Affiliate] [VERBOSE] Verbose logging enabled");
            Log.i("InsertAffiliate TAG", "[Insert Affiliate] [VERBOSE] Insert links enabled: " + insertLinks);
            Log.i("InsertAffiliate TAG", "[Insert Affiliate] [VERBOSE] Affiliate attribution timeout: " + (affiliateAttributionActiveTime > 0 ? affiliateAttributionActiveTime + " seconds" : "disabled"));
            Log.i("InsertAffiliate TAG", "[Insert Affiliate] [VERBOSE] Prevent affiliate transfer: " + preventAffiliateTransfer);
        }
        
        if (companyCode != null || code == null || code.isEmpty()) {
            Log.i("InsertAffiliate TAG", "[Insert Affiliate] SDK is already initialized with a company code that isn't null.");
        }
        companyCode = code;
        if (activity != null) {
            appContext = activity.getApplicationContext();
        }
        Log.i("InsertAffiliate TAG", "[Insert Affiliate] SDK initialized with company code: " + companyCode);
        storeAndReturnShortUniqueDeviceId(activity); // Saving device UUID
        
        if (verboseLogging) {
            Log.i("InsertAffiliate TAG", "[Insert Affiliate] [VERBOSE] SDK initialization completed");
        }

        // Report SDK initialization for onboarding verification (fire and forget)
        reportSdkInitIfNeeded(activity);

        // Automatically capture install referrer data if enabled
        if (insertLinks) {
            captureInstallReferrer(activity); // Deferred Deep Linking
        }
    }

    /**
     * Reports SDK initialization to the backend for onboarding verification.
     * Only reports once per install to minimize server load.
     * @param activity The activity context
     */
    private static void reportSdkInitIfNeeded(Activity activity) {
        new Thread(() -> {
            HttpURLConnection connection = null;
            try {
                SharedPreferences sharedPreferences = activity.getSharedPreferences("InsertAffiliate", Context.MODE_PRIVATE);

                // Only report once per install
                boolean alreadyReported = sharedPreferences.getBoolean("sdk_init_reported", false);
                if (alreadyReported) {
                    return;
                }

                if (verboseLogging) {
                    Log.i("InsertAffiliate TAG", "[Insert Affiliate] Reporting SDK initialization for onboarding verification...");
                }

                URL url = new URL("https://api.insertaffiliate.com/V1/onboarding/sdk-init");
                connection = (HttpURLConnection) url.openConnection();
                connection.setRequestMethod("POST");
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setDoOutput(true);

                JSONObject payload = new JSONObject();
                payload.put("companyId", companyCode);

                byte[] outputBytes = payload.toString().getBytes(StandardCharsets.UTF_8);
                connection.getOutputStream().write(outputBytes);

                int responseCode = connection.getResponseCode();
                if (responseCode == HttpURLConnection.HTTP_OK) {
                    SharedPreferences.Editor editor = sharedPreferences.edit();
                    editor.putBoolean("sdk_init_reported", true);
                    editor.apply();
                    if (verboseLogging) {
                        Log.i("InsertAffiliate TAG", "[Insert Affiliate] SDK initialization reported successfully");
                    }
                } else if (verboseLogging) {
                    Log.i("InsertAffiliate TAG", "[Insert Affiliate] SDK initialization report failed with status: " + responseCode);
                }
            } catch (Exception e) {
                // Silently fail - this is non-critical telemetry
                if (verboseLogging) {
                    Log.i("InsertAffiliate TAG", "[Insert Affiliate] SDK initialization report error: " + e.getMessage());
                }
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
        }).start();
    }

    /**
     * Reports a new affiliate association to the backend for tracking.
     * Only reports each unique affiliateIdentifier once to prevent duplicates.
     * @param activity The activity context
     * @param affiliateIdentifier The full affiliate identifier (shortCode-deviceId)
     * @param source The source of the association
     */
    private static void reportAffiliateAssociationIfNeeded(Activity activity, String affiliateIdentifier, AffiliateAssociationSource source) {
        new Thread(() -> {
            HttpURLConnection connection = null;
            try {
                if (companyCode == null || companyCode.isEmpty()) {
                    verboseLog("Cannot report affiliate association: no company code available");
                    return;
                }

                SharedPreferences sharedPreferences = activity.getSharedPreferences("InsertAffiliate", Context.MODE_PRIVATE);

                // Get the set of already-reported affiliate identifiers
                String reportedAssociationsJson = sharedPreferences.getString("reported_affiliate_associations", "[]");
                java.util.Set<String> reportedAssociations = new java.util.HashSet<>();
                try {
                    org.json.JSONArray jsonArray = new org.json.JSONArray(reportedAssociationsJson);
                    for (int i = 0; i < jsonArray.length(); i++) {
                        reportedAssociations.add(jsonArray.getString(i));
                    }
                } catch (Exception e) {
                    verboseLog("Error parsing reported associations: " + e.getMessage());
                }

                // Check if this affiliate identifier has already been reported
                if (reportedAssociations.contains(affiliateIdentifier)) {
                    verboseLog("Affiliate association already reported for: " + affiliateIdentifier + ", skipping");
                    return;
                }

                verboseLog("Reporting new affiliate association: " + affiliateIdentifier + " (source: " + source.getValue() + ")");

                URL url = new URL("https://api.insertaffiliate.com/V1/onboarding/affiliate-associated");
                connection = (HttpURLConnection) url.openConnection();
                connection.setRequestMethod("POST");
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setDoOutput(true);

                JSONObject payload = new JSONObject();
                payload.put("companyId", companyCode);
                payload.put("affiliateIdentifier", affiliateIdentifier);
                payload.put("source", source.getValue());
                payload.put("timestamp", java.time.Instant.now().toString());

                byte[] outputBytes = payload.toString().getBytes(StandardCharsets.UTF_8);
                connection.getOutputStream().write(outputBytes);

                int responseCode = connection.getResponseCode();
                if (responseCode == HttpURLConnection.HTTP_OK) {
                    // Add to reported set and persist
                    reportedAssociations.add(affiliateIdentifier);
                    org.json.JSONArray updatedArray = new org.json.JSONArray(reportedAssociations);
                    SharedPreferences.Editor editor = sharedPreferences.edit();
                    editor.putString("reported_affiliate_associations", updatedArray.toString());
                    editor.apply();
                    verboseLog("Affiliate association reported successfully for: " + affiliateIdentifier);
                } else {
                    verboseLog("Affiliate association report failed with status: " + responseCode);
                }
            } catch (Exception e) {
                // Silently fail - this is non-critical telemetry
                verboseLog("Affiliate association report error: " + e.getMessage());
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
        }).start();
    }

    public static String getCompanyCode() {
        return companyCode;
    }

    public static void reset() {
        companyCode = null;
        Log.i("InsertAffiliate TAG", "[Insert Affiliate] SDK has been reset.");
    }

    /**
     * Sets a callback to be notified whenever the affiliate identifier changes.
     * The callback is also immediately invoked with current values if an affiliate exists.
     * @param activity The activity context (required to check existing affiliate)
     * @param callback The callback to be invoked when the identifier changes
     */
    public static void setInsertAffiliateIdentifierChangeCallback(Activity activity, InsertAffiliateIdentifierChangeCallback callback) {
        identifierChangeCallback = callback;
        if (verboseLogging) {
            Log.i("InsertAffiliate TAG", "[Insert Affiliate] [VERBOSE] Affiliate identifier change callback " +
                  (callback != null ? "set" : "removed"));
        }

        // Fire callback immediately with existing values if affiliate exists
        if (callback != null && activity != null) {
            String existingIdentifier = returnInsertAffiliateIdentifier(activity, true); // Use ignoreTimeout to get raw identifier
            if (existingIdentifier != null && !existingIdentifier.isEmpty()) {
                String existingOfferCode = getStoredOfferCode(activity);
                verboseLog("Firing callback immediately with existing affiliate: " + existingIdentifier + ", offerCode: " + existingOfferCode);
                callbackExecutor.execute(() -> {
                    try {
                        callback.onIdentifierChanged(existingIdentifier, existingOfferCode);
                    } catch (Exception e) {
                        Log.e("InsertAffiliate TAG", "[Insert Affiliate] Error in immediate callback invocation: " + e.getMessage());
                    }
                });
            }
        }
    }

    /**
     * Sets a callback to be notified whenever the affiliate identifier changes
     * @param callback The callback to be invoked when the identifier changes
     * @deprecated Use setInsertAffiliateIdentifierChangeCallback(Activity, InsertAffiliateIdentifierChangeCallback) instead
     */
    @Deprecated
    public static void setInsertAffiliateIdentifierChangeCallback(InsertAffiliateIdentifierChangeCallback callback) {
        identifierChangeCallback = callback;
        if (verboseLogging) {
            Log.i("InsertAffiliate TAG", "[Insert Affiliate] [VERBOSE] Affiliate identifier change callback " +
                  (callback != null ? "set" : "removed"));
        }
    }

    // MARK: Short Codes
    public static boolean isShortCode(String link) {
        // Check if the link is between 3 and 25 characters long and contains only letters and numbers
        String regex = "^[a-zA-Z0-9]{3,25}$";
        return link != null && link.matches(regex);
    }

    /**
     * Validates a short code against the API and stores it if valid
     * @param activity The activity context
     * @param shortCode The short code to validate and set
     * @param callback Callback that receives validation result (true if valid, false if invalid)
     */
    public static void setShortCode(Activity activity, String shortCode, ShortCodeValidationCallback callback) {
        setShortCode(activity, shortCode, callback, null);
    }

    /**
     * Validates a short code against the API and stores it if valid.
     * @param activity The activity context
     * @param shortCode The short code to validate and set
     * @param callback Callback that receives validation result (true if valid, false if invalid)
     * @param onLookupFailed called when the check against the backend couldn't be completed
     *   (outage, timeout, malformed response) — not when the code is simply invalid, and not
     *   when the SDK itself isn't configured with a company code (that's a caller bug, not
     *   retryable). Use it to offer a retry instead of proceeding unattributed. Fires on a
     *   background thread; dispatch to the main thread yourself before touching UI.
     */
    public static void setShortCode(Activity activity, String shortCode, ShortCodeValidationCallback callback, Runnable onLookupFailed) {
        if (shortCode == null || shortCode.isEmpty()) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Error: Short code cannot be null or empty.");
            if (callback != null) callback.onValidationComplete(false);
            return;
        }

        // Convert short code to uppercase
        String capitalisedShortCode = shortCode.toUpperCase();

        // Ensure the short code is between 3 and 25 characters
        if (capitalisedShortCode.length() < 3 || capitalisedShortCode.length() > 25) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Error: Short code must be between 3 and 25 characters long.");
            if (callback != null) callback.onValidationComplete(false);
            return;
        }

        // Ensure the short code contains only letters and numbers
        if (!capitalisedShortCode.matches("^[a-zA-Z0-9]+$")) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Error: Short code must contain only letters and numbers.");
            if (callback != null) callback.onValidationComplete(false);
            return;
        }

        // Validate against API
        getAffiliateLookupResult(capitalisedShortCode, true, new AffiliateLookupCallback() {
            @Override
            public void onLookupComplete(AffiliateLookupResult result) {
                if (result.getStatus() == AffiliateLookupStatus.FOUND) {
                    // Valid short code, store it
                    storeInsertAffiliateReferringLink(activity, capitalisedShortCode, AffiliateAssociationSource.SHORT_CODE_MANUAL);
                    Log.i("InsertAffiliate TAG", "[Insert Affiliate] Short code " + capitalisedShortCode + " validated and stored successfully.");
                    if (callback != null) callback.onValidationComplete(true);
                } else {
                    // Invalid short code, or the lookup itself couldn't be completed
                    Log.e("InsertAffiliate TAG", "[Insert Affiliate] Short code " + capitalisedShortCode + " does not exist. Not storing.");
                    if (callback != null) callback.onValidationComplete(false);
                    if (result.getStatus() == AffiliateLookupStatus.LOOKUP_FAILED && onLookupFailed != null) {
                        onLookupFailed.run();
                    }
                }
            }
        });
    }

    // MARK: Device UUID
    private static String generateRandomString(int length) {
        String characters = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
        SecureRandom random = new SecureRandom();
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            int index = random.nextInt(characters.length());
            sb.append(characters.charAt(index));
        }
        return sb.toString();
    }

    private static String returnShortUniqueDeviceId(Activity activity) {
        SharedPreferences sharedPreferences = activity.getSharedPreferences("InsertAffiliate", Context.MODE_PRIVATE);
        return sharedPreferences.getString("shortUniqueDeviceID", null);
    }

    private static String storeAndReturnShortUniqueDeviceId(Activity activity) {
        verboseLog("Getting or generating user ID...");
        SharedPreferences sharedPreferences = activity.getSharedPreferences("InsertAffiliate", Context.MODE_PRIVATE);
        String savedAndroidId = sharedPreferences.getString("shortUniqueDeviceID", null);

        if (savedAndroidId == null) {
            verboseLog("No existing user ID found, generating new one...");
            // Get ANDROID_ID
            String androidId = Settings.Secure.getString(activity.getContentResolver(), Settings.Secure.ANDROID_ID);

            // If ANDROID_ID is null, generate a random string
            if (androidId == null) {
                androidId = generateRandomString(6);
            }

            // Save trimmed or original ID
            SharedPreferences.Editor editor = sharedPreferences.edit();
            String shortUniqueId = androidId.length() > 6 ? androidId.substring(0, 6) : androidId;
            editor.putString("shortUniqueDeviceID", shortUniqueId);
            editor.apply();
            verboseLog("Generated and saved new user ID: " + shortUniqueId);
        } else {
            verboseLog("Found existing user ID: " + savedAndroidId);
        }

        return sharedPreferences.getString("shortUniqueDeviceID", null);
    }

    public static String getUniqueId(Activity activity) {
        SharedPreferences sharedPreferences = activity.getSharedPreferences("InsertAffiliate", Context.MODE_PRIVATE);
        return sharedPreferences.getString("shortUniqueDeviceID", null);
    }

    public static void storeExpectedPlayStoreTransaction(Activity activity, String purchaseToken) {
        verboseLog("Storing expected store transaction with token: " + purchaseToken);
        
        String companyCode = getCompanyCode();
        if (companyCode == null || companyCode.isEmpty()) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Company code is not set. Please initialise the SDK with a valid company code.");
            verboseLog("Cannot store transaction: no company code available");
            return;
        }
    
        String shortCode = returnInsertAffiliateIdentifier(activity);
        if (shortCode == null || shortCode.isEmpty()) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] No affiliate identifier found. Please set one before tracking events.");
            verboseLog("Cannot store transaction: no affiliate identifier available");
            return;
        }
        
        verboseLog("Company code: " + companyCode + ", Short code: " + shortCode);
    
        // Build JSON payload
        JSONObject payload = new JSONObject();
        try {
            payload.put("UUID", purchaseToken);
            payload.put("companyCode", companyCode);
            payload.put("shortCode", shortCode);
            payload.put("storedDate", java.time.Instant.now().toString());  // ISO8601 date
        } catch (Exception e) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Failed to build JSON payload: " + e.getMessage());
            return;
        }
        
        Log.i("InsertAffiliate TAG", "[Insert Affiliate] Storing expected transaction: " + payload);
        verboseLog("Making API call to store expected transaction...");

        String apiUrl = "https://api.insertaffiliate.com/v1/api/app-store-webhook/create-expected-transaction";

        // Networking done on background thread
        new Thread(() -> {
            HttpURLConnection connection = null;
            try {
                URL url = new URL(apiUrl);
                connection = (HttpURLConnection) url.openConnection();
                connection.setRequestMethod("POST");
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setDoOutput(true);
    
                // Write JSON payload
                byte[] outputBytes = payload.toString().getBytes(StandardCharsets.UTF_8);
                connection.getOutputStream().write(outputBytes);
    
                int responseCode = connection.getResponseCode();
                verboseLog("API response status: " + responseCode);
                if (responseCode == HttpURLConnection.HTTP_OK) {
                    Log.i("InsertAffiliate TAG", "[Insert Affiliate] Expected transaction stored successfully.");
                    verboseLog("Expected transaction stored successfully on server");
                } else {
                    BufferedReader reader = new BufferedReader(new InputStreamReader(connection.getErrorStream()));
                    StringBuilder response = new StringBuilder();
                    String line;
                    while ((line = reader.readLine()) != null) {
                        response.append(line);
                    }
                    Log.e("InsertAffiliate TAG", "[Insert Affiliate] Failed to store expected transaction with status code: " + responseCode + ". Response: " + response);
                    verboseLog("API error response: " + response);
                }
            } catch (Exception e) {
                Log.e("InsertAffiliate TAG", "[Insert Affiliate] Error storing expected transaction: " + e.getMessage());
                verboseLog("Network error storing transaction: " + e.getMessage());
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
        }).start();
    }

    // MARK: Setting Insert Affiliate Link
    public static void setInsertAffiliateIdentifier(Activity activity, String referringLink) {
        Log.i("InsertAffiliate TAG", "[Insert Affiliate] Setting affiliate identifier.");
        verboseLog("Input referringLink: " + referringLink);
        
        // Check if the companyCode is set
        if (companyCode == null || companyCode.isEmpty()) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Company code is not set. Please initialize the SDK with a valid company code.");
            verboseLog("Company code missing, cannot proceed with API call");
            return;
        }

        verboseLog("Checking if referring link is already a short code...");
        // Check if the link is already a short code
        if (isShortCode(referringLink)) {
            Log.i("InsertAffiliate TAG","[Insert Affiliate] Referring link is already a short code.");
            verboseLog("Link is already a short code, storing directly");
            storeInsertAffiliateReferringLink(activity, referringLink, AffiliateAssociationSource.REFERRING_LINK);
            return;
        }
        
        verboseLog("Link is not a short code, will convert via API");

        verboseLog("Encoding referring link for API call...");
        // Encoding the long form referring link before using it to try and get the Short Link from our API
        String encodedAffiliateLink;
        try {
            encodedAffiliateLink = URLEncoder.encode(referringLink, StandardCharsets.UTF_8.toString());
        } catch (Exception e) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Failed to encode referring link: " + e.getMessage());
            verboseLog("Error encoding referring link: " + e.getMessage());
            storeInsertAffiliateReferringLink(activity, referringLink, AffiliateAssociationSource.REFERRING_LINK);
            return;
        }

        String urlString = "https://api.insertaffiliate.com/V1/convert-deep-link-to-short-link?companyId="
            + companyCode 
            + "&deepLinkUrl=" 
            + encodedAffiliateLink;

        verboseLog("Making API request to convert deep link to short code...");
        
        try {
            URL url = new URL(urlString);
            // Perform the GET request in a new thread
            new Thread(() -> {
                HttpURLConnection connection = null;
                try {
                    connection = (HttpURLConnection) url.openConnection();
                    connection.setRequestMethod("GET");
                    connection.setRequestProperty("Content-Type", "application/json");
    
                    int responseCode = connection.getResponseCode();
                    if (responseCode == HttpURLConnection.HTTP_OK) {
                        BufferedReader in = new BufferedReader(new InputStreamReader(connection.getInputStream()));
                        StringBuilder response = new StringBuilder();
                        String inputLine;
    
                        while ((inputLine = in.readLine()) != null) {
                            response.append(inputLine);
                        }
                        in.close();
    
                        JSONObject jsonResponse = new JSONObject(response.toString());
                        String shortLink = jsonResponse.optString("shortLink");
    
                        if (!shortLink.isEmpty()) {
                            Log.i("InsertAffiliate TAG", "[Insert Affiliate] Short link received: " + shortLink);
                            storeInsertAffiliateReferringLink(activity, shortLink, AffiliateAssociationSource.REFERRING_LINK);
                        } else {
                            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Unexpected JSON format");
                            storeInsertAffiliateReferringLink(activity, referringLink, AffiliateAssociationSource.REFERRING_LINK);
                        }
                    } else {
                        Log.e("InsertAffiliate TAG", "[Insert Affiliate] Failed with HTTP code: " + responseCode);
                        storeInsertAffiliateReferringLink(activity, referringLink, AffiliateAssociationSource.REFERRING_LINK);
                    }
                } catch (Exception e) {
                    Log.e("InsertAffiliate TAG", "[Insert Affiliate] Error: " + e.getMessage());
                    storeInsertAffiliateReferringLink(activity, referringLink, AffiliateAssociationSource.REFERRING_LINK);
                } finally {
                    if (connection != null) {
                        connection.disconnect();
                    }
                }
            }).start();
        } catch (MalformedURLException e) {
            Log.e("InsertAffiliate TAG", "Invalid URL: " + urlString);
            storeInsertAffiliateReferringLink(activity, referringLink, AffiliateAssociationSource.REFERRING_LINK);
        }

        // Log success
        Log.i("InsertAffiliate TAG", "[Insert Affiliate] Referring link saved successfully: " + referringLink);
    }

    private static void storeInsertAffiliateReferringLink(Activity activity, String referringLink, AffiliateAssociationSource source) {
        Log.i("InsertAffiliate TAG", "[Insert Affiliate] Storing affiliate identifier: " + referringLink + " (source: " + source.getValue() + ")");

        SharedPreferences sharedPreferences
                = activity.getSharedPreferences("InsertAffiliate", Context.MODE_PRIVATE
        );

        // Check if this is a new or different affiliate identifier
        String existingLink = sharedPreferences.getString("referring_link", null);
        boolean isNewOrDifferent = existingLink == null || !existingLink.equals(referringLink);

        if (!isNewOrDifferent) {
            verboseLog("Link " + referringLink + " is already stored, skipping duplicate storage");
            return;
        }

        // Check if transfer prevention is enabled and we have an existing affiliate
        if (preventAffiliateTransfer && existingLink != null && !existingLink.isEmpty()) {
            verboseLog("Transfer blocked: preventAffiliateTransfer is enabled. Existing affiliate: " + existingLink + ", attempted new affiliate: " + referringLink);
            Log.i("InsertAffiliate TAG", "[Insert Affiliate] Affiliate transfer blocked - existing attribution preserved: " + existingLink);
            // Still notify callback with the existing affiliate (not the new one)
            notifyIdentifierChange(activity);
            return;
        }

        SharedPreferences.Editor editor = sharedPreferences
                .edit();
        editor.putString("referring_link", referringLink);

        // Store the attribution date for new affiliate identifier
        long currentTimeSeconds = System.currentTimeMillis() / 1000;
        editor.putLong("affiliate_stored_date", currentTimeSeconds);
        verboseLog("New affiliate identifier stored with fresh attribution date: " + currentTimeSeconds);

        editor.commit();

        // Note: notifyIdentifierChange is called from retrieveAndStoreOfferCode after offer code is fetched
        // This ensures callback receives both identifier AND offer code together
        Log.i("InsertAffiliate TAG", "[Insert Affiliate] Attempting to fetch offer code for stored affiliate identifier...");
        retrieveAndStoreOfferCode(activity, referringLink);

        // Report this new affiliate association to the backend (fire and forget)
        String fullIdentifier = returnInsertAffiliateIdentifier(activity, true);
        if (fullIdentifier != null) {
            reportAffiliateAssociationIfNeeded(activity, fullIdentifier, source);
        }
    }

    public static String returnInsertAffiliateIdentifier(Activity activity) {
        return returnInsertAffiliateIdentifier(activity, false);
    }
    
    public static String returnInsertAffiliateIdentifier(Activity activity, boolean ignoreTimeout) {
        verboseLog("Getting insert affiliate identifier (ignoreTimeout: " + ignoreTimeout + ")...");
        SharedPreferences sharedPreferences
                = activity.getSharedPreferences("InsertAffiliate", Context.MODE_PRIVATE
        );
        String shortUniqueDeviceID = sharedPreferences.getString("shortUniqueDeviceID", "");
        String referring_link = sharedPreferences.getString("referring_link", "");
        
        verboseLog("SharedPreferences - referringLink: " + (referring_link.isEmpty() ? "empty" : referring_link) + ", shortUniqueDeviceID: " + (shortUniqueDeviceID.isEmpty() ? "empty" : shortUniqueDeviceID));

        if (referring_link == null || referring_link.isEmpty()) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] No affiliate identifier found. Please set one before tracking events.");
            verboseLog("No affiliate identifier found in storage");
            return null;
        }
        
        // Check timeout only if not ignoring timeout and timeout is configured
        if (!ignoreTimeout && affiliateAttributionActiveTime > 0) {
            if (!isAffiliateAttributionValid(activity)) {
                Log.i("InsertAffiliate TAG", "[Insert Affiliate] Affiliate attribution has expired");
                verboseLog("Affiliate attribution expired, returning null");
                return null;
            }
        }
        
        String identifier = referring_link + "-" + shortUniqueDeviceID;
        verboseLog("Found identifier: " + identifier);
        return identifier;
    }

    // MARK: Play Install Referrer
    /**
     * Captures install referrer data from Google Play Store
     * This method automatically extracts referral parameters and processes them
     * @param activity The activity context
     */
    private static void captureInstallReferrer(Activity activity) {
        verboseLog("Starting install referrer capture...");
        
        InstallReferrerClient referrerClient = InstallReferrerClient.newBuilder(activity).build();
        referrerClient.startConnection(new InstallReferrerStateListener() {
            @Override
            public void onInstallReferrerSetupFinished(int responseCode) {
                switch (responseCode) {
                    case InstallReferrerClient.InstallReferrerResponse.OK:
                        verboseLog("Install referrer setup successful");
                        try {
                            ReferrerDetails details = referrerClient.getInstallReferrer();
                            String rawReferrer = details.getInstallReferrer();
                            
                            verboseLog("Raw referrer data: " + rawReferrer);
                            
                            if (rawReferrer != null && !rawReferrer.isEmpty()) {
                                processInstallReferrerData(activity, rawReferrer);
                            } else {
                                verboseLog("No referrer data found");
                            }
                        } catch (Exception e) {
                            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Error getting install referrer details: " + e.getMessage());
                            verboseLog("Error getting referrer details: " + e.getMessage());
                        }
                        referrerClient.endConnection();
                        break;
                        
                    case InstallReferrerClient.InstallReferrerResponse.FEATURE_NOT_SUPPORTED:
                        verboseLog("Install referrer feature not supported on this device");
                        break;
                        
                    case InstallReferrerClient.InstallReferrerResponse.SERVICE_UNAVAILABLE:
                        verboseLog("Install referrer service unavailable");
                        break;
                        
                    default:
                        verboseLog("Install referrer setup failed with code: " + responseCode);
                        break;
                }
            }

            @Override
            public void onInstallReferrerServiceDisconnected() {
                verboseLog("Install referrer service disconnected");
            }
        });
    }

    /**
     * Processes the raw install referrer data and extracts insertAffiliate parameter
     * @param activity The activity context
     * @param rawReferrer The raw referrer string from Play Store
     */
    private static void processInstallReferrerData(Activity activity, String rawReferrer) {
        verboseLog("Processing install referrer data...");
        
        try {
            // Parse the referrer string directly for insertAffiliate parameter
            String insertAffiliate = null;
            
            // Look for insertAffiliate=value in the raw referrer string
            if (rawReferrer.contains("insertAffiliate=")) {
                String[] params = rawReferrer.split("&");
                for (String param : params) {
                    if (param.startsWith("insertAffiliate=")) {
                        insertAffiliate = param.substring("insertAffiliate=".length());
                        break;
                    }
                }
            }
            
            verboseLog("Extracted insertAffiliate parameter: " + insertAffiliate);
            
            // If we have insertAffiliate parameter, use it as the affiliate identifier
            if (insertAffiliate != null && !insertAffiliate.isEmpty()) {
                verboseLog("Found insertAffiliate parameter, setting as affiliate identifier: " + insertAffiliate);
                storeInsertAffiliateReferringLink(activity, insertAffiliate, AffiliateAssociationSource.INSTALL_REFERRER);
            } else {
                verboseLog("No insertAffiliate parameter found in referrer data");
            }
            
        } catch (Exception e) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Error processing install referrer data: " + e.getMessage());
            verboseLog("Error processing referrer data: " + e.getMessage());
        }
    }

    // MARK: Event Tracking
    public static String trackEvent(Activity activity, String eventName) {
        verboseLog("Tracking event: " + eventName);
        
        if (companyCode == null || companyCode.isEmpty()) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Company code is not set. Please initialise the SDK with a valid company code.");
            verboseLog("Cannot track event: no company code available");
            return "[Insert Affiliate] Company code is not set. Please initialise the SDK with a valid company code.";
        }
        
        Log.i("InsertAffiliate TAG", "track event called with - companyCode: " + companyCode);
        
        String deepLinkParam = returnInsertAffiliateIdentifier(activity);
        if (deepLinkParam == null) {
            Log.i("InsertAffiliate TAG", "[Insert Affiliate] No affiliate identifier found. Please set one before tracking events.");
            verboseLog("Cannot track event: no affiliate identifier available");
            return "[Insert Affiliate] No affiliate identifier found. Please set one before tracking events by opening a link from an affiliate.";
        }
        
        verboseLog("Deep link param: " + deepLinkParam);

        JsonObject jsonParams = new JsonObject();
        jsonParams.addProperty("eventName", eventName);
        jsonParams.addProperty("companyId", companyCode);

        // URL encode the deepLinkParam if the Android version supports it
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            deepLinkParam = URLEncoder.encode(deepLinkParam, StandardCharsets.UTF_8);
        }

        jsonParams.addProperty("deepLinkParam", deepLinkParam);
        
        verboseLog("Track event payload: " + jsonParams.toString());
        verboseLog("Making API call to track event...");

        Retrofit retrofit = new Retrofit.Builder()
            .baseUrl(Api.BASE_URL_INSERT_AFFILIATE)
            .addConverterFactory(GsonConverterFactory.create())
            .client(new OkHttpClient.Builder().build())
            .build();

        Api api = retrofit.create(Api.class);

        Call<JsonObject> call = api.trackevent(jsonParams);

        call.enqueue(new Callback<JsonObject>() {
            public void onResponse(Call<JsonObject> call, Response<JsonObject> response) {
                int responseCode = response.code();
                verboseLog("Track event API response status: " + responseCode);
                Log.d("InsertAffiliate response: ", "" + response.body());

                if (responseCode == 200) {
                    responseMessage = "[Insert Affiliate] Track Event Success";
                    Log.i("InsertAffiliate TAG", "[Insert Affiliate] Event tracked successfully");
                    verboseLog("Event tracked successfully on server");
                } else {
                    responseMessage = "[Insert Affiliate] Failed to track event with status code: " + responseCode;
                    Log.i("InsertAffiliate TAG", "[Insert Affiliate] Failed to track event with status code: " + responseCode);
                    verboseLog("Track event API error: status " + responseCode + ", response: " + response.body());
                }
            }

            public void onFailure(Call<JsonObject> call, Throwable t) {
                Log.i("InsertAffiliate TAG", "Error While Tracking Event");
                verboseLog("Network error tracking event: " + t.getMessage());
                responseMessage = "Error";
            }
        });

        return responseMessage;
    }


    // MARK: Validation with Iaptic API
    public String validatePurchaseWithIapticAPI(
        Activity activity,
        String appname,
        String publicKey,
        String subscriptionId,
        String purchaseId,
        String purchaseToken,
        String receipt,
        String signature
    ) {
        JsonObject jsonParams = new JsonObject();
        JsonObject objTrans = new JsonObject();
        JsonObject objAddData = new JsonObject();

        objTrans.addProperty("type", "android-playstore");
        objTrans.addProperty("id", purchaseId);
        objTrans.addProperty("purchaseToken", purchaseToken);
        objTrans.addProperty("receipt", receipt);
        objTrans.addProperty("signature", signature);

        objAddData.addProperty("applicationUsername",
            returnInsertAffiliateIdentifier(activity));

        jsonParams.addProperty("id", subscriptionId);
        jsonParams.addProperty("type", "paid subscription");
        jsonParams.add("transaction", objTrans);
        jsonParams.add("additionalData", objAddData);

        Retrofit retrofit = new Retrofit.Builder()
                .baseUrl(Api.BASE_URL_IAPTIC_VALIDATOR)
                .client(new OkHttpClient.Builder().build())
                .addConverterFactory(GsonConverterFactory.create())
                .addConverterFactory(ScalarsConverterFactory.create())
                .build();

        Api api = retrofit.create(Api.class);

        String yourIapticAuthHeader = appname + ":" + publicKey;
        String baseauth = Base64.encodeToString(yourIapticAuthHeader.getBytes(), Base64.NO_WRAP);
        Call<JsonObject> call = api.validaterec(jsonParams, "Basic " + baseauth);
        call.enqueue(new Callback<JsonObject>() {
            public void onResponse(Call<JsonObject> call, Response<JsonObject> response) {
                Log.i("InsertAffiliate TAG", "Receipt Validated Successfully");
                message = "Success";
            }

            public void onFailure(Call<JsonObject> call, Throwable t) {
                Log.i("InsertAffiliate TAG", "Error While Validating Receipt");
                message = "Error";
            }
        });

        return message;
    }

    // MARK: Offer Codes
    /**
     * Fetches an offer code from the Insert Affiliate API for the given affiliate link
     * @param affiliateLink The affiliate link to fetch the offer code for
     * @param callback Callback that receives the offer code (null if not found or error)
     */
    public static void fetchOfferCode(String affiliateLink, OfferCodeCallback callback) {
        if (companyCode == null || companyCode.isEmpty()) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Cannot fetch offer code: no company code available");
            callback.onOfferCodeReceived(null);
            return;
        }
        
        if (affiliateLink == null || affiliateLink.isEmpty()) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Failed to encode affiliate link");
            callback.onOfferCodeReceived(null);
            return;
        }

        String encodedAffiliateLink;
        try {
            encodedAffiliateLink = URLEncoder.encode(affiliateLink, StandardCharsets.UTF_8.toString());
        } catch (Exception e) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Failed to encode affiliate link");
            callback.onOfferCodeReceived(null);
            return;
        }

        String offerCodeUrlString = "https://api.insertaffiliate.com/v1/affiliateReturnOfferCode/" + companyCode + "/" + encodedAffiliateLink + "?platformType=android";

        try {
            URL offerCodeUrl = new URL(offerCodeUrlString);
            
            new Thread(() -> {
                HttpURLConnection connection = null;
                try {
                    connection = (HttpURLConnection) offerCodeUrl.openConnection();
                    connection.setRequestMethod("GET");
                    connection.setRequestProperty("Content-Type", "application/json");

                    int responseCode = connection.getResponseCode();
                    if (responseCode == HttpURLConnection.HTTP_OK) {
                        BufferedReader in = new BufferedReader(new InputStreamReader(connection.getInputStream()));
                        StringBuilder response = new StringBuilder();
                        String inputLine;

                        while ((inputLine = in.readLine()) != null) {
                            response.append(inputLine);
                        }
                        in.close();

                        String rawOfferCode = response.toString();

                        // Check for specific error strings from API
                        if (rawOfferCode.contains("errorofferCodeNotFound") ||
                            rawOfferCode.contains("errorAffiliateoffercodenotfoundinanycompany") ||
                            rawOfferCode.contains("errorAffiliateoffercodenotfoundinanycompanyAffiliatelinkwas") ||
                            rawOfferCode.contains("Routenotfound")) {
                            Log.i("InsertAffiliate TAG", "[Insert Affiliate] Offer code not found or invalid: " + rawOfferCode);
                            callback.onOfferCodeReceived(null);
                        } else {
                            String cleanedOfferCode = cleanOfferCode(rawOfferCode);
                            Log.i("InsertAffiliate TAG", "[Insert Affiliate] Successfully fetched and cleaned offer code: " + cleanedOfferCode);
                            callback.onOfferCodeReceived(cleanedOfferCode);
                        }
                    } else {
                        Log.e("InsertAffiliate TAG", "[Insert Affiliate] Error fetching offer code: HTTP " + responseCode);
                        callback.onOfferCodeReceived(null);
                    }
                } catch (Exception e) {
                    Log.e("InsertAffiliate TAG", "[Insert Affiliate] Error fetching offer code: " + e.getMessage());
                    callback.onOfferCodeReceived(null);
                } finally {
                    if (connection != null) {
                        connection.disconnect();
                    }
                }
            }).start();
        } catch (MalformedURLException e) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Invalid offer code URL");
            callback.onOfferCodeReceived(null);
        }
    }

    /**
     * Retrieves and stores an offer code for the given affiliate link
     * Also notifies the callback with updated identifier and offer code
     * @param activity The activity context
     * @param affiliateLink The affiliate link to fetch the offer code for
     */
    public static void retrieveAndStoreOfferCode(Activity activity, String affiliateLink) {
        Log.i("InsertAffiliate TAG", "[Insert Affiliate] Attempting to retrieve and store offer code for: " + affiliateLink);

        fetchOfferCode(affiliateLink, new OfferCodeCallback() {
            @Override
            public void onOfferCodeReceived(String offerCode) {
                SharedPreferences sharedPreferences = activity.getSharedPreferences("InsertAffiliate", Context.MODE_PRIVATE);
                SharedPreferences.Editor editor = sharedPreferences.edit();

                if (offerCode != null && !offerCode.isEmpty()) {
                    // Store the offer code
                    editor.putString("offer_code", offerCode);
                    Log.i("InsertAffiliate TAG", "[Insert Affiliate] Successfully stored offer code: " + offerCode);
                    Log.i("InsertAffiliate TAG", "[Insert Affiliate] Offer code retrieved and stored successfully");
                } else {
                    Log.i("InsertAffiliate TAG", "[Insert Affiliate] No valid offer code found to store");
                    // Clear stored offer code if none found
                    editor.putString("offer_code", "");
                }

                editor.apply();

                // Notify callback with both identifier and offer code now that offer code is available
                notifyIdentifierChange(activity);
            }
        });
    }
    
    /**
     * Gets the stored offer code from SharedPreferences
     * @param activity The activity context
     * @return The stored offer code, or null if none exists
     */
    public static String getStoredOfferCode(Activity activity) {
        try {
            SharedPreferences sharedPreferences = activity.getSharedPreferences("InsertAffiliate", Context.MODE_PRIVATE);
            String offerCode = sharedPreferences.getString("offer_code", null);
            return (offerCode != null && !offerCode.isEmpty()) ? offerCode : null;
        } catch (Exception e) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Error getting stored offer code: " + e.getMessage());
            return null;
        }
    }

    /**
     * Cleans an offer code by removing special characters, keeping only alphanumeric, underscores, and dashes
     * @param offerCode The offer code to clean
     * @return The cleaned offer code
     */
    private static String cleanOfferCode(String offerCode) {
        if (offerCode == null) {
            return "";
        }
        // Remove special characters, keep only alphanumeric, underscores, and dashes
        return offerCode.replaceAll("[^a-zA-Z0-9_-]", "");
    }
    
    /**
     * Removes special characters from a string, keeping only alphanumeric characters
     * @param input The input string to clean
     * @return The cleaned string with only alphanumeric characters
     * @deprecated Use cleanOfferCode instead
     */
    private static String removeSpecialCharacters(String input) {
        if (input == null) {
            return "";
        }
        return input.replaceAll("[^a-zA-Z0-9]", "");
    }

    /**
     * Helper method for verbose logging
     * @param message The message to log if verbose logging is enabled
     */
    private static void verboseLog(String message) {
        if (verboseLogging) {
            Log.i("InsertAffiliate TAG", "[Insert Affiliate] [VERBOSE] " + message);
        }
    }

    /**
     * Checks if the current affiliate attribution is still valid based on timeout settings
     * @param activity The activity context
     * @return true if attribution is valid, false if expired or no timeout configured
     */
    public static boolean isAffiliateAttributionValid(Activity activity) {
        // If no timeout is configured, attribution is always valid
        if (affiliateAttributionActiveTime <= 0) {
            verboseLog("No timeout configured, attribution is valid");
            return true;
        }
        
        SharedPreferences sharedPreferences = activity.getSharedPreferences("InsertAffiliate", Context.MODE_PRIVATE);
        long storedDate = sharedPreferences.getLong("affiliate_stored_date", 0);
        
        if (storedDate == 0) {
            verboseLog("No stored date found, attribution is invalid");
            return false;
        }
        
        long currentTimeSeconds = System.currentTimeMillis() / 1000;
        long timeDifference = currentTimeSeconds - storedDate;
        
        boolean isValid = timeDifference <= affiliateAttributionActiveTime;
        verboseLog("Attribution validity check - stored: " + storedDate + ", current: " + currentTimeSeconds + ", difference: " + timeDifference + "s, timeout: " + affiliateAttributionActiveTime + "s, valid: " + isValid);
        
        return isValid;
    }
    
    /**
     * Gets the date when the affiliate identifier was stored
     * @param activity The activity context
     * @return The timestamp in seconds since epoch when affiliate was stored, or 0 if not found
     */
    public static long getAffiliateStoredDate(Activity activity) {
        SharedPreferences sharedPreferences = activity.getSharedPreferences("InsertAffiliate", Context.MODE_PRIVATE);
        long storedDate = sharedPreferences.getLong("affiliate_stored_date", 0);
        verboseLog("Getting affiliate stored date: " + storedDate);
        return storedDate;
    }

    /**
     * Gets the Unix timestamp (in milliseconds) when the affiliate attribution will expire
     * @param activity The activity context
     * @return The expiry timestamp in milliseconds, or null if no timeout is configured or no affiliate exists
     */
    public static Long getAffiliateExpiryTimestamp(Activity activity) {
        // If no timeout is configured, return null
        if (affiliateAttributionActiveTime <= 0) {
            verboseLog("No timeout configured, returning null for expiry timestamp");
            return null;
        }

        long storedDateSeconds = getAffiliateStoredDate(activity);
        if (storedDateSeconds == 0) {
            verboseLog("No stored date found, returning null for expiry timestamp");
            return null;
        }

        // Convert stored date to milliseconds and add timeout (also converted to milliseconds)
        long expiryTimestamp = (storedDateSeconds * 1000) + (affiliateAttributionActiveTime * 1000);
        verboseLog("Calculated expiry timestamp: " + expiryTimestamp + " (storedDate: " + storedDateSeconds + "s, timeout: " + affiliateAttributionActiveTime + "s)");
        return expiryTimestamp;
    }

    /**
     * Safely notifies the affiliate identifier change callback with both identifier and offer code
     * @param activity The activity context to get the current identifier and offer code
     */
    private static void notifyIdentifierChange(Activity activity) {
        InsertAffiliateIdentifierChangeCallback callback = identifierChangeCallback;
        if (callback != null) {
            String identifier = returnInsertAffiliateIdentifier(activity);
            String offerCode = getStoredOfferCode(activity);
            callbackExecutor.execute(() -> {
                try {
                    callback.onIdentifierChanged(identifier, offerCode);
                    verboseLog("Notified callback of identifier change: " + identifier + ", offerCode: " + offerCode);
                } catch (Exception e) {
                    Log.e("InsertAffiliate TAG", "[Insert Affiliate] Error in identifier change callback: " + e.getMessage());
                }
            });
        }
    }

    /**
     * Callback interface for offer code fetching operations
     */
    public interface OfferCodeCallback {
        void onOfferCodeReceived(String offerCode);
    }

    /**
     * Handles deep links containing insertAffiliate parameter and App Links (https:// URLs)
     * This method should be called from Activity.onCreate() and Activity.onNewIntent()
     * @param activity The activity context
     * @param intent The intent containing the deep link data
     */
    public static void handleInsertLink(Activity activity, Intent intent) {
        if (intent == null || intent.getData() == null) {
            verboseLog("No intent or URI data found in handleInsertLink");
            return;
        }

        Uri uri = intent.getData();
        verboseLog("InsertAffiliate: Processing Insert Link URI: " + uri.toString());

        // Handle App Links (https:// URLs from insertaffiliate.link or custom domains)
        String scheme = uri.getScheme();
        if ("https".equals(scheme) || "http".equals(scheme)) {
            handleAppLink(activity, uri);
            return;
        }

        // Handle custom URL scheme deep links with insertAffiliate query parameter
        String insertAffiliate = uri.getQueryParameter("insertAffiliate");

        if (insertAffiliate != null && !insertAffiliate.isEmpty()) {
            verboseLog("Found insertAffiliate parameter: " + insertAffiliate);
            Log.i("InsertAffiliate TAG", "[Insert Affiliate] Deep link detected with insertAffiliate parameter: " + insertAffiliate);

            // Set the affiliate identifier using the found parameter
            storeInsertAffiliateReferringLink(activity, insertAffiliate, AffiliateAssociationSource.DEEP_LINK_ANDROID);
        } else {
            verboseLog("No insertAffiliate parameter found in deep link");
        }
    }

    /**
     * Handles Android App Links (https:// URLs)
     * Supports formats:
     *   - https://insertaffiliate.link/companyCode/shortCode
     *   - https://insertaffiliate.link/V1/companyCode/shortCode (legacy)
     *   - https://customdomain.com/companyCode/shortCode
     * Links on other hosts are ignored unless the first path segment is the initialized company code.
     * @param activity The activity context
     * @param uri The App Link URI
     */
    private static void handleAppLink(Activity activity, Uri uri) {
        List<String> pathSegments = uri.getPathSegments();

        String urlCompanyCode;
        String shortCode;

        if (pathSegments.size() >= 3 && "V1".equals(pathSegments.get(0))) {
            // Legacy format: /V1/companyCode/shortCode
            urlCompanyCode = pathSegments.get(1);
            shortCode = pathSegments.get(2);
        } else if (pathSegments.size() >= 2) {
            // Current format: /companyCode/shortCode
            urlCompanyCode = pathSegments.get(0);
            shortCode = pathSegments.get(1);
        } else {
            verboseLog("Invalid App Link format: " + uri.toString());
            return;
        }

        verboseLog("App Link detected - Company: " + urlCompanyCode + ", Short code: " + shortCode);
        Log.i("InsertAffiliate TAG", "[Insert Affiliate] App Link detected - Company: " + urlCompanyCode + ", Short code: " + shortCode);

        // Validate company code matches initialized one
        if (companyCode != null && !urlCompanyCode.equalsIgnoreCase(companyCode)) {
            String host = uri.getHost();
            if (host == null || !host.contains("insertaffiliate.link")) {
                // A custom domain link that isn't for this company (e.g. the app's own https links)
                Log.w("InsertAffiliate TAG", "[Insert Affiliate] Custom domain link on " + host + " has company code (" + urlCompanyCode + ") that doesn't match initialized company code (" + companyCode + "), ignoring");
                return;
            }
            verboseLog("Warning: URL company code (" + urlCompanyCode + ") doesn't match initialized company code (" + companyCode + ")");
        }

        validateAndStoreShortCode(activity, shortCode.toUpperCase(), urlCompanyCode, AffiliateAssociationSource.APP_LINK);
    }

    /**
     * Asks the backend to validate a short code from a link, then stores the server's user code.
     * An explicit "not found" (404, or an error in the body) discards the code. When the server
     * can't confirm or reject it (network failure, server error, unreadable response), the code
     * from the link is stored rather than losing the attribution.
     */
    private static void validateAndStoreShortCode(Activity activity, String shortCode, String linkCompanyCode, AffiliateAssociationSource source) {
        // Storing the same identifier is a no-op, so skip the call (it counts as a click)
        SharedPreferences sharedPreferences = activity.getSharedPreferences("InsertAffiliate", Context.MODE_PRIVATE);
        String existingLink = sharedPreferences.getString("referring_link", "");
        if (existingLink != null && existingLink.equalsIgnoreCase(shortCode)) {
            verboseLog("Short code " + shortCode + " is already stored, skipping lookup");
            return;
        }

        new Thread(() -> {
            HttpURLConnection connection = null;
            String unverifiedReason;
            String confirmedUserCode = null;
            try {
                URL url = new URL("https://insertaffiliate.link/V1/getDeepLinkData/" + Uri.encode(linkCompanyCode) + "/" + Uri.encode(shortCode));
                verboseLog("Fetching deep link data from: " + url);
                connection = (HttpURLConnection) url.openConnection();
                connection.setRequestMethod("GET");
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setConnectTimeout(10000);
                connection.setReadTimeout(10000);

                int responseCode = connection.getResponseCode();
                verboseLog("Deep link data response status: " + responseCode);

                if (responseCode == HttpURLConnection.HTTP_NOT_FOUND) {
                    Log.e("InsertAffiliate TAG", "[Insert Affiliate] Deep link not found. The short code '" + shortCode + "' may not exist for company '" + linkCompanyCode + "'. Not storing it.");
                    return;
                } else if (responseCode == 429) {
                    Log.w("InsertAffiliate TAG", "[Insert Affiliate] Rate limited. The short code '" + shortCode + "' was not stored.");
                    return;
                } else if (responseCode != HttpURLConnection.HTTP_OK) {
                    Log.e("InsertAffiliate TAG", "[Insert Affiliate] Error fetching deep link data: HTTP " + responseCode);
                    unverifiedReason = "The server could not confirm the short code";
                } else {
                    BufferedReader in = new BufferedReader(new InputStreamReader(connection.getInputStream()));
                    StringBuilder response = new StringBuilder();
                    String inputLine;
                    while ((inputLine = in.readLine()) != null) {
                        response.append(inputLine);
                    }
                    in.close();

                    if (response.length() == 0) {
                        unverifiedReason = "The server returned no data";
                    } else {
                        JSONObject jsonResponse = new JSONObject(response.toString());
                        verboseLog("Deep link data response: " + jsonResponse);

                        if (jsonResponse.opt("error") instanceof String) {
                            Log.e("InsertAffiliate TAG", "[Insert Affiliate] API returned error: " + jsonResponse.optString("error") + ". The short code '" + shortCode + "' was not found. Not storing it.");
                            return;
                        }

                        JSONObject data = jsonResponse.optJSONObject("data");
                        JSONObject deepLink = data == null ? null : data.optJSONObject("deepLink");
                        String userCode = deepLink == null || deepLink.isNull("userCode") ? "" : deepLink.optString("userCode", "");
                        if (userCode.isEmpty()) {
                            unverifiedReason = "The server response did not include a user code";
                        } else {
                            verboseLog("User code extracted: " + userCode);
                            confirmedUserCode = userCode;
                            unverifiedReason = null;
                        }
                    }
                }
            } catch (Exception e) {
                Log.e("InsertAffiliate TAG", "[Insert Affiliate] Error fetching deep link data: " + e.getMessage());
                unverifiedReason = "Could not get a valid response from the server";
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }

            if (confirmedUserCode != null) {
                storeInsertAffiliateReferringLink(activity, confirmedUserCode, source);
                return;
            }

            Log.i("InsertAffiliate TAG", "[Insert Affiliate] " + unverifiedReason + ". Storing short code '" + shortCode + "' from the link without server confirmation.");
            storeInsertAffiliateReferringLink(activity, shortCode, source);
        }).start();
    }

    /**
     * Callback interface for affiliate identifier change notifications
     */
    public interface InsertAffiliateIdentifierChangeCallback {
        void onIdentifierChanged(String identifier, String offerCode);
    }

    /**
     * Callback interface for short code validation
     */
    public interface ShortCodeValidationCallback {
        void onValidationComplete(boolean isValid);
    }

    /**
     * Callback interface for affiliate details fetching operations
     */
    public interface AffiliateDetailsCallback {
        void onAffiliateDetailsReceived(AffiliateDetails details);
    }

    /**
     * Data class for affiliate details
     */
    public static class AffiliateDetails {
        private String affiliateName;
        private String affiliateShortCode;
        private String deeplinkUrl;

        public AffiliateDetails(String affiliateName, String affiliateShortCode, String deeplinkUrl) {
            this.affiliateName = affiliateName;
            this.affiliateShortCode = affiliateShortCode;
            this.deeplinkUrl = deeplinkUrl;
        }

        public String getAffiliateName() {
            return affiliateName;
        }

        public String getAffiliateShortCode() {
            return affiliateShortCode;
        }

        public String getDeeplinkUrl() {
            return deeplinkUrl;
        }
    }

    /**
     * LOOKUP_FAILED (outage, timeout, malformed response) may be worth retrying.
     * NOT_CONFIGURED (no company code set) never will be — it's always a bug in the calling
     * app, not the code or backend.
     */
    public enum AffiliateLookupStatus { FOUND, NOT_FOUND, LOOKUP_FAILED, NOT_CONFIGURED }

    public static class AffiliateLookupResult {
        private final AffiliateLookupStatus status;
        private final AffiliateDetails details; // null unless status == FOUND

        public AffiliateLookupResult(AffiliateLookupStatus status, AffiliateDetails details) {
            this.status = status;
            this.details = details;
        }

        public AffiliateLookupStatus getStatus() {
            return status;
        }

        public AffiliateDetails getDetails() {
            return details;
        }
    }

    public interface AffiliateLookupCallback {
        void onLookupComplete(AffiliateLookupResult result);
    }

    /**
     * Fetches affiliate details for a given short code without setting it
     * @param shortCode The short code to fetch details for
     * @param callback Callback that receives the affiliate details (null if not found or error)
     */
    public static void getAffiliateDetails(String shortCode, AffiliateDetailsCallback callback) {
        getAffiliateDetails(shortCode, false, callback);
    }

    /**
     * Kept for backward compatibility: collapses NOT_FOUND and LOOKUP_FAILED into the same null
     * result, exactly as before. Use getAffiliateLookupResult if you need to tell an invalid
     * code apart from a backend outage.
     */
    public static void getAffiliateDetails(String shortCode, boolean trackUsage, AffiliateDetailsCallback callback) {
        getAffiliateLookupResult(shortCode, trackUsage, result -> callback.onAffiliateDetailsReceived(result.getDetails()));
    }

    /**
     * Fetches affiliate details for a given short code without setting it, distinguishing "no
     * affiliate matches this code" from "couldn't check" (backend outage, timeout, missing
     * company code).
     * @param shortCode The short code to fetch details for
     * @param trackUsage whether to record this lookup against the affiliate's usage count
     * @param callback Callback that receives an AffiliateLookupResult with a status of FOUND,
     *   NOT_FOUND, LOOKUP_FAILED, or NOT_CONFIGURED
     */
    public static void getAffiliateLookupResult(String shortCode, boolean trackUsage, AffiliateLookupCallback callback) {
        if (companyCode == null || companyCode.isEmpty()) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Cannot get affiliate details: no company code available");
            callback.onLookupComplete(new AffiliateLookupResult(AffiliateLookupStatus.NOT_CONFIGURED, null));
            return;
        }

        if (shortCode == null || shortCode.isEmpty()) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Short code cannot be null or empty");
            callback.onLookupComplete(new AffiliateLookupResult(AffiliateLookupStatus.NOT_FOUND, null));
            return;
        }

        // Convert short code to uppercase
        String capitalisedShortCode = shortCode.toUpperCase();

        // Validate short code format
        if (capitalisedShortCode.length() < 3 || capitalisedShortCode.length() > 25) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Short code must be between 3 and 25 characters long");
            callback.onLookupComplete(new AffiliateLookupResult(AffiliateLookupStatus.NOT_FOUND, null));
            return;
        }

        if (!capitalisedShortCode.matches("^[a-zA-Z0-9]+$")) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Short code must contain only letters and numbers");
            callback.onLookupComplete(new AffiliateLookupResult(AffiliateLookupStatus.NOT_FOUND, null));
            return;
        }

        String apiUrl = "https://api.insertaffiliate.com/V1/checkAffiliateExists";

        // Build JSON payload
        JSONObject payload = new JSONObject();
        try {
            payload.put("companyId", companyCode);
            payload.put("affiliateCode", capitalisedShortCode);
            if (trackUsage) {
                payload.put("trackUsage", true);
            }
        } catch (Exception e) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Failed to build JSON payload: " + e.getMessage());
            callback.onLookupComplete(new AffiliateLookupResult(AffiliateLookupStatus.LOOKUP_FAILED, null));
            return;
        }

        verboseLog("Getting affiliate details for: " + capitalisedShortCode);

        new Thread(() -> {
            HttpURLConnection connection = null;
            try {
                URL url = new URL(apiUrl);
                connection = (HttpURLConnection) url.openConnection();
                connection.setRequestMethod("POST");
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setDoOutput(true);
                // Without this, a hung connection blocks indefinitely instead of failing.
                connection.setConnectTimeout(10000);
                connection.setReadTimeout(10000);

                // Write JSON payload
                byte[] outputBytes = payload.toString().getBytes(StandardCharsets.UTF_8);
                connection.getOutputStream().write(outputBytes);

                int responseCode = connection.getResponseCode();
                verboseLog("Affiliate details response status: " + responseCode);

                if (responseCode == HttpURLConnection.HTTP_OK) {
                    BufferedReader in = new BufferedReader(new InputStreamReader(connection.getInputStream()));
                    StringBuilder response = new StringBuilder();
                    String inputLine;

                    while ((inputLine = in.readLine()) != null) {
                        response.append(inputLine);
                    }
                    in.close();

                    JSONObject jsonResponse = new JSONObject(response.toString());
                    verboseLog("Affiliate details response: " + jsonResponse.toString());

                    // isNull() covers both a missing "exists" key and an explicit JSON null —
                    // optBoolean() would otherwise silently default either to false (NOT_FOUND).
                    if (jsonResponse.isNull("exists")) {
                        Log.e("InsertAffiliate TAG", "[Insert Affiliate] Response missing or null 'exists' field for short code: " + capitalisedShortCode);
                        callback.onLookupComplete(new AffiliateLookupResult(AffiliateLookupStatus.LOOKUP_FAILED, null));
                    } else if (!jsonResponse.optBoolean("exists", false)) {
                        Log.i("InsertAffiliate TAG", "[Insert Affiliate] Affiliate not found for short code: " + capitalisedShortCode);
                        callback.onLookupComplete(new AffiliateLookupResult(AffiliateLookupStatus.NOT_FOUND, null));
                    } else if (!jsonResponse.has("affiliate")) {
                        // Exists but the affiliate payload is missing — malformed, not a real not-found.
                        Log.e("InsertAffiliate TAG", "[Insert Affiliate] Affiliate exists but response is missing affiliate details for short code: " + capitalisedShortCode);
                        callback.onLookupComplete(new AffiliateLookupResult(AffiliateLookupStatus.LOOKUP_FAILED, null));
                    } else {
                        JSONObject affiliate = jsonResponse.getJSONObject("affiliate");
                        String affiliateName = affiliate.optString("affiliateName", "");
                        String affiliateShortCode = affiliate.optString("affiliateShortCode", capitalisedShortCode);
                        String deeplinkUrl = affiliate.optString("deeplinkurl", "");

                        AffiliateDetails details = new AffiliateDetails(affiliateName, affiliateShortCode, deeplinkUrl);
                        Log.i("InsertAffiliate TAG", "[Insert Affiliate] Successfully fetched affiliate details for: " + affiliateName);
                        callback.onLookupComplete(new AffiliateLookupResult(AffiliateLookupStatus.FOUND, details));
                    }
                } else {
                    Log.e("InsertAffiliate TAG", "[Insert Affiliate] Error fetching affiliate details: HTTP " + responseCode);
                    callback.onLookupComplete(new AffiliateLookupResult(AffiliateLookupStatus.LOOKUP_FAILED, null));
                }
            } catch (Exception e) {
                Log.e("InsertAffiliate TAG", "[Insert Affiliate] Error fetching affiliate details: " + e.getMessage());
                callback.onLookupComplete(new AffiliateLookupResult(AffiliateLookupStatus.LOOKUP_FAILED, null));
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
        }).start();
    }

    // MARK: In-App Referrals
    // Lets the app make its own user an affiliate, read that user's referral
    // stats and show a drop-in "Refer a friend" screen. Reading the user's own
    // stats needs the device token the server issues on enrol/verify; it is
    // kept in private SharedPreferences, one per company, and never logged.

    private static final String SDK_AFFILIATE_BASE_URL = "https://api.insertaffiliate.com/V1/sdk/affiliate";
    private static final String REFERRER_PREFS = "InsertAffiliateReferrer";
    private static final String REFERRER_TOKEN_KEY_PREFIX = "referrer_token_";
    static final String NOT_ENROLLED = "NOT_ENROLLED";
    private static final Object REFERRER_TOKEN_LOCK = new Object();

    /**
     * Callback interface for createAffiliateForUser and verifyAffiliateCode
     */
    public interface AffiliateUserResultCallback {
        void onResult(AffiliateUserResult result);
    }

    /**
     * Callback interface for getMyAffiliateDetails
     */
    public interface MyAffiliateDetailsCallback {
        void onMyAffiliateDetailsReceived(MyAffiliateDetails details);
    }

    /**
     * Callback interface for setReferrerAccount
     */
    public interface ReferrerAccountCallback {
        void onResult(boolean saved);
    }

    /**
     * Callback interface for getReferralProgramConfig
     */
    public interface ReferralProgramConfigCallback {
        void onConfigReceived(ReferralProgramConfig config);
    }

    // Like MyAffiliateDetailsCallback, plus why details are null (NOT_ENROLLED,
    // NETWORK_ERROR or SERVER_ERROR), so the drop-in screen can tell them apart.
    interface MyAffiliateDetailsLoadCallback {
        void onLoaded(MyAffiliateDetails details, String errorCode);
    }

    /**
     * Makes the app's user an affiliate of this company and connects this device.
     * Pass your logged-in user's email. If the email already belongs to an affiliate
     * (for example after a reinstall), the server emails a 6-digit code instead and
     * the result is verificationRequired: collect the code and call verifyAffiliateCode.
     * The callback runs on a background thread.
     * @param email The user's email
     * @param name The user's display name (optional, may be null)
     * @param callback Receives created, verificationRequired or error
     */
    public static void createAffiliateForUser(String email, String name, AffiliateUserResultCallback callback) {
        createAffiliateForUser(email, name, null, callback);
    }

    /**
     * Same as createAffiliateForUser(email, name, callback), and also sends the
     * user's own accounts so the server can grant their referrer rewards.
     * The callback runs on a background thread.
     * @param email The user's email
     * @param name The user's display name (optional, may be null)
     * @param options The user's RevenueCat / Adapty app user id and Google Play purchase token (optional, may be null)
     * @param callback Receives created, verificationRequired or error
     */
    public static void createAffiliateForUser(String email, String name, ReferrerAccountOptions options, AffiliateUserResultCallback callback) {
        JsonObject body = referrerRequestBody(email, name, options);
        if (body == null) {
            AffiliateUserResult notInitialized = AffiliateUserResult.error(AffiliateUserResult.ERROR_NOT_INITIALIZED,
                "Initialise the SDK with a company code first.");
            new Thread(() -> deliverResult(callback, notInitialized)).start();
            return;
        }
        verboseLog("Creating affiliate for app user...");
        sendEnrolRequest("/enrol", body, callback);
    }

    /**
     * Finishes connecting with the 6-digit code emailed after createAffiliateForUser
     * returned verificationRequired. The callback runs on a background thread.
     */
    public static void verifyAffiliateCode(String email, String code, AffiliateUserResultCallback callback) {
        verifyAffiliateCode(email, code, null, callback);
    }

    /**
     * Finishes connecting with the 6-digit code emailed after createAffiliateForUser
     * returned verificationRequired. The callback runs on a background thread.
     * @param email The same email passed to createAffiliateForUser
     * @param code The 6-digit code from the email. Spaces and dashes are ignored and any script's digits are accepted
     * @param name The user's display name (optional, used if a new affiliate is created)
     * @param callback Receives connected, created or error
     */
    public static void verifyAffiliateCode(String email, String code, String name, AffiliateUserResultCallback callback) {
        verifyAffiliateCode(email, code, name, null, callback);
    }

    /**
     * Same as verifyAffiliateCode(email, code, name, callback), and also sends the
     * user's own accounts so the server can grant their referrer rewards.
     * The callback runs on a background thread.
     * @param email The same email passed to createAffiliateForUser
     * @param code The 6-digit code from the email. Spaces and dashes are ignored and any script's digits are accepted
     * @param name The user's display name (optional, used if a new affiliate is created)
     * @param options The user's RevenueCat / Adapty app user id and Google Play purchase token (optional, may be null)
     * @param callback Receives connected, created or error
     */
    public static void verifyAffiliateCode(String email, String code, String name, ReferrerAccountOptions options, AffiliateUserResultCallback callback) {
        JsonObject body = referrerRequestBody(email, name, options);
        if (body == null) {
            AffiliateUserResult notInitialized = AffiliateUserResult.error(AffiliateUserResult.ERROR_NOT_INITIALIZED,
                "Initialise the SDK with a company code first.");
            new Thread(() -> deliverResult(callback, notInitialized)).start();
            return;
        }
        body.addProperty("code", InAppReferrals.normalizeEmailCode(code));
        verboseLog("Verifying affiliate code...");
        sendEnrolRequest("/verify", body, callback);
    }

    /**
     * Fetches the connected user's affiliate details and referral stats.
     * Returns null when this device is not connected, or when the request fails.
     * If the server no longer recognises the device, the stored token is cleared.
     * The callback runs on a background thread.
     */
    public static void getMyAffiliateDetails(MyAffiliateDetailsCallback callback) {
        loadMyAffiliateDetails((details, errorCode) -> {
            deliverDetails(callback, details);
        });
    }

    /**
     * Saves the connected user's own accounts (RevenueCat / Adapty app user id,
     * Google Play purchase token) for an existing referrer. Use it when the user
     * subscribes or logs in after joining; the server then grants any rewards
     * that were waiting. Receives false when this device is not connected or the
     * request fails. If the server no longer recognises the device, the stored
     * token is cleared. The callback runs on a background thread.
     * @param options The user's accounts
     * @param callback Receives true when saved (optional, may be null)
     */
    public static void setReferrerAccount(ReferrerAccountOptions options, ReferrerAccountCallback callback) {
        String token = getReferrerToken();
        if (token == null || token.isEmpty()) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Cannot set referrer account: user is not an affiliate yet. Call createAffiliateForUser first.");
            new Thread(() -> deliverSaved(callback, false)).start();
            return;
        }
        JsonObject body = InAppReferrals.identityBody(options, referrerDeviceId());
        verboseLog("Saving referrer account...");
        new Thread(() -> {
            SdkAffiliateResponse response = sdkAffiliateRequest("POST", "/me/identity", body.toString(), token);
            if (InAppReferrals.isConnectionGone(response.status, response.body)) {
                Log.i("InsertAffiliate TAG", "[Insert Affiliate] Referrer connection is no longer valid (" +
                    InAppReferrals.errorCode(response.body) + "). Clearing it.");
                clearReferrerToken(token);
                deliverSaved(callback, false);
                return;
            }
            boolean saved = InAppReferrals.parseIdentitySaved(response.status, response.body);
            if (saved) {
                Log.i("InsertAffiliate TAG", "[Insert Affiliate] Referrer account saved.");
            } else {
                Log.e("InsertAffiliate TAG", "[Insert Affiliate] Error saving referrer account: HTTP " + response.status);
            }
            deliverSaved(callback, saved);
        }).start();
    }

    /**
     * True when this device holds a referrer token for this company. Local check only.
     */
    public static boolean isUserAnAffiliate() {
        String token = getReferrerToken();
        return token != null && !token.isEmpty();
    }

    /**
     * Disconnects this device from the user's affiliate account (for example on app logout).
     * The affiliate, their earnings and their dashboard are untouched.
     */
    public static void signOutAffiliate() {
        clearReferrerToken();
        Log.i("InsertAffiliate TAG", "[Insert Affiliate] Signed out of in-app referrals on this device.");
    }

    /**
     * Fetches the in-app referral settings from the dashboard (on/off, headline,
     * reward text, colour). Returns null on failure. The callback runs on a background thread.
     */
    public static void getReferralProgramConfig(ReferralProgramConfigCallback callback) {
        if (companyCode == null || companyCode.isEmpty()) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Cannot get referral program config: no company code available");
            new Thread(() -> deliverConfig(callback, null)).start();
            return;
        }
        new Thread(() -> {
            String encodedCompany;
            try {
                encodedCompany = URLEncoder.encode(companyCode, StandardCharsets.UTF_8.toString());
            } catch (Exception e) {
                encodedCompany = companyCode;
            }
            SdkAffiliateResponse response = sdkAffiliateRequest("GET", "/config/" + encodedCompany, null, null);
            ReferralProgramConfig config = null;
            if (response.status == HttpURLConnection.HTTP_OK) {
                config = InAppReferrals.parseConfig(response.body);
            } else {
                Log.e("InsertAffiliate TAG", "[Insert Affiliate] Error fetching referral program config: HTTP " + response.status);
            }
            deliverConfig(callback, config);
        }).start();
    }

    /**
     * Opens the system share sheet with the connected user's referral link
     * (or code, for Short Code Only apps), using the default message.
     */
    public static void shareReferralLink(Activity activity) {
        shareReferralLink(activity, null);
    }

    /**
     * Opens the system share sheet with the connected user's referral link.
     * Does nothing if this device is not connected.
     * @param activity The activity to present the share sheet from
     * @param message Text to share with the link (optional). May use {link} and {code} placeholders.
     */
    public static void shareReferralLink(Activity activity, String message) {
        if (activity == null) {
            return;
        }
        loadMyAffiliateDetails((details, errorCode) -> {
            if (details == null) {
                Log.e("InsertAffiliate TAG", "[Insert Affiliate] Cannot share referral link: " +
                    (NOT_ENROLLED.equals(errorCode) ? "user is not an affiliate yet. Call createAffiliateForUser first." : "could not load affiliate details."));
                return;
            }
            getReferralProgramConfig(config -> {
                String companyName = config != null ? config.getCompanyName() : "";
                String text = InAppReferrals.buildShareText(
                    details.getDeeplinkUrl(), details.getAffiliateShortCode(), companyName, message);
                activity.runOnUiThread(() -> openShareSheet(activity, text));
            });
        });
    }

    /**
     * Presents the drop-in "Refer a friend" screen with default options.
     */
    public static void showReferAFriend(Activity activity) {
        showReferAFriend(activity, null);
    }

    /**
     * Presents the drop-in "Refer a friend" screen. It handles joining (including the
     * emailed code step), then shows the user's code, link, share button and stats.
     * Call from the main thread.
     * @param activity The activity to present from
     * @param options Prefill, copy and theme options (optional)
     */
    public static void showReferAFriend(Activity activity, ReferAFriendOptions options) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Cannot show Refer a friend: activity is not available");
            return;
        }
        if (companyCode == null || companyCode.isEmpty()) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Cannot show Refer a friend: no company code available");
            return;
        }
        new ReferAFriendDialog(activity, options != null ? options : new ReferAFriendOptions()).show();
    }

    // Opens the Android share sheet. Share sheet only: no contacts access.
    static void openShareSheet(Activity activity, String text) {
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_TEXT, text);
        try {
            activity.startActivity(Intent.createChooser(send, null));
        } catch (Exception e) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Could not open share sheet: " + e.getMessage());
        }
    }

    // Same as getMyAffiliateDetails, but reports why details are missing.
    static void loadMyAffiliateDetails(MyAffiliateDetailsLoadCallback callback) {
        String token = getReferrerToken();
        if (token == null || token.isEmpty()) {
            verboseLog("No referrer token stored, user is not an affiliate on this device");
            new Thread(() -> callback.onLoaded(null, NOT_ENROLLED)).start();
            return;
        }
        new Thread(() -> {
            SdkAffiliateResponse response = sdkAffiliateRequest("GET", "/me", null, token);
            if (response.status == HttpURLConnection.HTTP_OK) {
                MyAffiliateDetails details = InAppReferrals.parseMyAffiliateDetails(response.body);
                callback.onLoaded(details, details == null ? AffiliateUserResult.ERROR_SERVER : null);
                return;
            }
            if (InAppReferrals.isConnectionGone(response.status, response.body)) {
                // INVALID_TOKEN or AFFILIATE_NOT_FOUND: this device is no longer connected.
                Log.i("InsertAffiliate TAG", "[Insert Affiliate] Referrer connection is no longer valid (" +
                    InAppReferrals.errorCode(response.body) + "). Clearing it.");
                // A newer connection made meanwhile stays; report a retryable error instead.
                boolean cleared = clearReferrerToken(token);
                callback.onLoaded(null, cleared ? NOT_ENROLLED : AffiliateUserResult.ERROR_SERVER);
                return;
            }
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Error fetching my affiliate details: HTTP " + response.status);
            callback.onLoaded(null, response.status < 0 ? AffiliateUserResult.ERROR_NETWORK : AffiliateUserResult.ERROR_SERVER);
        }).start();
    }

    private static JsonObject referrerRequestBody(String email, String name, ReferrerAccountOptions options) {
        if (companyCode == null || companyCode.isEmpty()) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Company code is not set. Please initialise the SDK with a valid company code.");
            return null;
        }
        JsonObject body = new JsonObject();
        body.addProperty("companyId", companyCode);
        body.addProperty("email", email == null ? "" : email.trim());
        body.addProperty("name", name == null ? "" : name.trim());
        body.addProperty("platform", InAppReferrals.PLATFORM);
        InAppReferrals.addReferrerAccount(body, options, referrerDeviceId());
        return body;
    }

    // The device id from the "{shortCode}-{deviceId}" insert affiliate identifier,
    // so the server's self-referral checks match. Null before init.
    private static String referrerDeviceId() {
        if (appContext == null) {
            return null;
        }
        return appContext.getSharedPreferences("InsertAffiliate", Context.MODE_PRIVATE)
            .getString("shortUniqueDeviceID", null);
    }

    private static void sendEnrolRequest(String path, JsonObject body, AffiliateUserResultCallback callback) {
        new Thread(() -> {
            SdkAffiliateResponse response = sdkAffiliateRequest("POST", path, body.toString(), null);
            InAppReferrals.EnrolResponse parsed = InAppReferrals.parseEnrolResponse(response.status, response.body);
            if (parsed.token != null) {
                storeReferrerToken(parsed.token);
            }
            AffiliateUserResult result = parsed.result;
            if (result.isSuccess()) {
                Log.i("InsertAffiliate TAG", "[Insert Affiliate] In-app referrer " + result.getStatus() + ".");
            } else if (result.isVerificationRequired()) {
                Log.i("InsertAffiliate TAG", "[Insert Affiliate] Email code sent. Call verifyAffiliateCode with the 6-digit code.");
            } else {
                Log.e("InsertAffiliate TAG", "[Insert Affiliate] In-app referrer request failed: " + result.getErrorCode() + " " + result.getErrorMessage());
            }
            deliverResult(callback, result);
        }).start();
    }

    private static void deliverResult(AffiliateUserResultCallback callback, AffiliateUserResult result) {
        if (callback == null) return;
        try {
            callback.onResult(result);
        } catch (Exception e) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Error in affiliate result callback: " + e.getMessage());
        }
    }

    private static void deliverDetails(MyAffiliateDetailsCallback callback, MyAffiliateDetails details) {
        if (callback == null) return;
        try {
            callback.onMyAffiliateDetailsReceived(details);
        } catch (Exception e) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Error in my affiliate details callback: " + e.getMessage());
        }
    }

    private static void deliverConfig(ReferralProgramConfigCallback callback, ReferralProgramConfig config) {
        if (callback == null) return;
        try {
            callback.onConfigReceived(config);
        } catch (Exception e) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Error in referral program config callback: " + e.getMessage());
        }
    }

    private static void deliverSaved(ReferrerAccountCallback callback, boolean saved) {
        if (callback == null) return;
        try {
            callback.onResult(saved);
        } catch (Exception e) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Error in referrer account callback: " + e.getMessage());
        }
    }

    private static final class SdkAffiliateResponse {
        final int status; // -1 when the request did not reach the server
        final String body;

        SdkAffiliateResponse(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    // Blocking request to /V1/sdk/affiliate; call from a background thread.
    // Bodies are never logged because enrol/verify responses carry the token.
    private static SdkAffiliateResponse sdkAffiliateRequest(String method, String path, String jsonBody, String token) {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(SDK_AFFILIATE_BASE_URL + path);
            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod(method);
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(20000);
            connection.setRequestProperty("Accept", "application/json");
            if (token != null) {
                connection.setRequestProperty("X-Insert-Affiliate-Token", token);
            }
            if (jsonBody != null) {
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setDoOutput(true);
                connection.getOutputStream().write(jsonBody.getBytes(StandardCharsets.UTF_8));
            }

            int responseCode = connection.getResponseCode();
            verboseLog("In-app referrals " + method + " " + path.split("/")[1] + " response status: " + responseCode);

            java.io.InputStream stream = responseCode >= 400 ? connection.getErrorStream() : connection.getInputStream();
            StringBuilder response = new StringBuilder();
            if (stream != null) {
                BufferedReader in = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
                String line;
                while ((line = in.readLine()) != null) {
                    response.append(line);
                }
                in.close();
            }
            return new SdkAffiliateResponse(responseCode, response.toString());
        } catch (Exception e) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] In-app referrals network error: " + e.getMessage());
            return new SdkAffiliateResponse(-1, null);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    // MARK: Referrer token storage

    private static SharedPreferences referrerPrefs() {
        return appContext == null ? null : appContext.getSharedPreferences(REFERRER_PREFS, Context.MODE_PRIVATE);
    }

    private static String referrerTokenKey() {
        return companyCode == null || companyCode.isEmpty() ? null : REFERRER_TOKEN_KEY_PREFIX + companyCode;
    }

    private static String getReferrerToken() {
        SharedPreferences prefs = referrerPrefs();
        String key = referrerTokenKey();
        if (prefs == null || key == null) {
            return null;
        }
        return prefs.getString(key, null);
    }

    private static void storeReferrerToken(String token) {
        SharedPreferences prefs = referrerPrefs();
        String key = referrerTokenKey();
        if (prefs == null || key == null) {
            Log.e("InsertAffiliate TAG", "[Insert Affiliate] Cannot store referrer connection: SDK is not initialised");
            return;
        }
        synchronized (REFERRER_TOKEN_LOCK) {
            prefs.edit().putString(key, token).apply();
        }
    }

    private static void clearReferrerToken() {
        SharedPreferences prefs = referrerPrefs();
        String key = referrerTokenKey();
        if (prefs != null && key != null) {
            synchronized (REFERRER_TOKEN_LOCK) {
                prefs.edit().remove(key).apply();
            }
        }
    }

    // Clears the stored token only while it is still sentToken, so a rejected
    // request never removes a newer connection made while it was in flight.
    // Returns true when the token was cleared.
    private static boolean clearReferrerToken(String sentToken) {
        SharedPreferences prefs = referrerPrefs();
        String key = referrerTokenKey();
        if (prefs == null || key == null || sentToken == null) {
            return false;
        }
        synchronized (REFERRER_TOKEN_LOCK) {
            if (!sentToken.equals(prefs.getString(key, null))) {
                return false;
            }
            prefs.edit().remove(key).apply();
            return true;
        }
    }
}
