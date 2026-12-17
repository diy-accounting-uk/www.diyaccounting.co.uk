/*
 * SPDX-License-Identifier: LicenseRef-PolyForm-Internal-Use-1.0.0
 * Copyright (C) 2006-2026 DIY Accounting Limited
 */

package co.uk.diyaccounting.gateway.stacks;

import static co.uk.diyaccounting.gateway.utils.Kind.infof;
import static co.uk.diyaccounting.gateway.utils.KindCdk.cfnOutput;
import static co.uk.diyaccounting.gateway.utils.KindCdk.ensureLogGroupWithDependency;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.immutables.value.Value;
import software.amazon.awscdk.ArnComponents;
import software.amazon.awscdk.AssetHashType;
import software.amazon.awscdk.Duration;
import software.amazon.awscdk.Environment;
import software.amazon.awscdk.Expiration;
import software.amazon.awscdk.RemovalPolicy;
import software.amazon.awscdk.Size;
import software.amazon.awscdk.Stack;
import software.amazon.awscdk.StackProps;
import software.amazon.awscdk.Tags;
import software.amazon.awscdk.services.certificatemanager.Certificate;
import software.amazon.awscdk.services.cloudfront.AllowedMethods;
import software.amazon.awscdk.services.cloudfront.BehaviorOptions;
import software.amazon.awscdk.services.cloudfront.Distribution;
import software.amazon.awscdk.services.cloudfront.Function;
import software.amazon.awscdk.services.cloudfront.FunctionAssociation;
import software.amazon.awscdk.services.cloudfront.FunctionCode;
import software.amazon.awscdk.services.cloudfront.FunctionEventType;
import software.amazon.awscdk.services.cloudfront.FunctionRuntime;
import software.amazon.awscdk.services.cloudfront.HeadersFrameOption;
import software.amazon.awscdk.services.cloudfront.IOrigin;
import software.amazon.awscdk.services.cloudfront.OriginRequestPolicy;
import software.amazon.awscdk.services.cloudfront.ResponseCustomHeader;
import software.amazon.awscdk.services.cloudfront.ResponseCustomHeadersBehavior;
import software.amazon.awscdk.services.cloudfront.ResponseHeadersContentSecurityPolicy;
import software.amazon.awscdk.services.cloudfront.ResponseHeadersContentTypeOptions;
import software.amazon.awscdk.services.cloudfront.ResponseHeadersCorsBehavior;
import software.amazon.awscdk.services.cloudfront.ResponseHeadersFrameOptions;
import software.amazon.awscdk.services.cloudfront.ResponseHeadersPolicy;
import software.amazon.awscdk.services.cloudfront.ResponseHeadersReferrerPolicy;
import software.amazon.awscdk.services.cloudfront.ResponseHeadersStrictTransportSecurity;
import software.amazon.awscdk.services.cloudfront.ResponseHeadersXSSProtection;
import software.amazon.awscdk.services.cloudfront.ResponseSecurityHeadersBehavior;
import software.amazon.awscdk.services.cloudfront.S3OriginAccessControl;
import software.amazon.awscdk.services.cloudfront.SSLMethod;
import software.amazon.awscdk.services.cloudfront.Signing;
import software.amazon.awscdk.services.cloudfront.ViewerProtocolPolicy;
import software.amazon.awscdk.services.cloudfront.origins.S3BucketOrigin;
import software.amazon.awscdk.services.cloudfront.origins.S3BucketOriginWithOACProps;
import software.amazon.awscdk.services.cognito.CfnIdentityPool;
import software.amazon.awscdk.services.cognito.CfnIdentityPoolRoleAttachment;
import software.amazon.awscdk.services.iam.ArnPrincipal;
import software.amazon.awscdk.services.iam.FederatedPrincipal;
import software.amazon.awscdk.services.iam.PolicyStatement;
import software.amazon.awscdk.services.iam.Role;
import software.amazon.awscdk.services.iam.ServicePrincipal;
import software.amazon.awscdk.services.logs.CfnDelivery;
import software.amazon.awscdk.services.logs.CfnDeliveryDestination;
import software.amazon.awscdk.services.logs.CfnDeliveryDestinationProps;
import software.amazon.awscdk.services.logs.CfnDeliveryProps;
import software.amazon.awscdk.services.logs.CfnDeliverySource;
import software.amazon.awscdk.services.logs.CfnDeliverySourceProps;
import software.amazon.awscdk.services.logs.ILogGroup;
import software.amazon.awscdk.services.oam.CfnLink;
import software.amazon.awscdk.services.rum.CfnAppMonitor;
import software.amazon.awscdk.services.s3.BlockPublicAccess;
import software.amazon.awscdk.services.s3.Bucket;
import software.amazon.awscdk.services.s3.BucketEncryption;
import software.amazon.awscdk.services.s3.assets.AssetOptions;
import software.amazon.awscdk.services.s3.deployment.BucketDeployment;
import software.amazon.awscdk.services.s3.deployment.Source;
import software.constructs.Construct;

/**
 * GatewayStack: S3 + CloudFront for the diyaccounting.co.uk gateway static site.
 * <p>
 * Key differences from ApexStack:
 * - No Route53 records (those live in root account, managed by root.diyaccounting.co.uk repo)
 * - No Lambda function URL integration
 * - Simpler CSP (no API connections, no Cognito domain, beyond the RUM/Cognito identity
 *   endpoints its own web vitals monitoring needs)
 * - Cert referenced by ARN, not created by CDK (cross-account zone problem)
 */
public class GatewayStack extends Stack {

    private static final String consoleCaptureRoleName = "gateway-console-capture-read";
    private static final String consoleCaptureAccountRootArn = "arn:aws:iam::972912397388:root";
    private static final String consoleCapturePrincipalArn = "arn:aws:iam::972912397388:role/prod-env-console-capture";
    private static final String consoleCaptureExternalId = "submit-console-capture";

    public final Bucket originBucket;
    public final Distribution distribution;
    public final BucketDeployment webDeployment;

    @Value.Immutable
    public interface GatewayStackProps extends StackProps {
        @Override
        Environment getEnv();

        @Override
        @Value.Default
        default Boolean getCrossRegionReferences() {
            return false;
        }

        String envName();

        String certificateArn();

        String docRootPath();

        /** Domain names for the CloudFront distribution (e.g. ci-gateway.diyaccounting.co.uk) */
        List<String> domainNames();

        /** ARN of Submit's us-east-1 CloudWatch OAM sink; blank skips the cross-account metrics link. */
        @Value.Default
        default String metricsSinkArn() {
            return "";
        }

        static ImmutableGatewayStackProps.Builder builder() {
            return ImmutableGatewayStackProps.builder();
        }
    }

    public GatewayStack(final Construct scope, final String id, final GatewayStackProps props) {
        super(scope, id, StackProps.builder().env(props.getEnv()).build());

        String resourcePrefix = props.envName() + "-gateway";

        // Apply cost allocation tags
        Tags.of(this).add("Environment", props.envName());
        Tags.of(this).add("Application", "@diy-accounting-uk/www.diyaccounting.co.uk/gateway");
        Tags.of(this).add("CostCenter", "@diy-accounting-uk/www.diyaccounting.co.uk");
        Tags.of(this).add("Owner", "@diy-accounting-uk/www.diyaccounting.co.uk");
        Tags.of(this).add("Project", "@diy-accounting-uk/www.diyaccounting.co.uk");
        Tags.of(this).add("Stack", "GatewayStack");
        Tags.of(this).add("ManagedBy", "aws-cdk");
        Tags.of(this).add("BillingPurpose", "gateway-static-site");
        Tags.of(this).add("ResourceType", "static-site");
        Tags.of(this).add("Criticality", "low");
        Tags.of(this).add("DataClassification", "public");
        Tags.of(this).add("BackupRequired", "false");
        Tags.of(this).add("MonitoringEnabled", "true");

        // TLS certificate from existing ACM (must be in us-east-1 for CloudFront)
        var cert = Certificate.fromCertificateArn(this, resourcePrefix + "-WebCert", props.certificateArn());

        // S3 origin bucket — no explicit bucketName so each account gets a unique name
        // (S3 bucket names are globally unique; hardcoding causes collisions during account migration)
        this.originBucket = Bucket.Builder.create(this, resourcePrefix + "-OriginBucket")
                .versioned(false)
                .blockPublicAccess(BlockPublicAccess.BLOCK_ALL)
                .encryption(BucketEncryption.S3_MANAGED)
                .removalPolicy(RemovalPolicy.DESTROY)
                .autoDeleteObjects(true)
                .build();
        infof("Created origin bucket %s", this.originBucket.getBucketName());

        this.originBucket.addToResourcePolicy(PolicyStatement.Builder.create()
                .sid("AllowCloudFrontReadViaOAC")
                .principals(List.of(new ServicePrincipal("cloudfront.amazonaws.com")))
                .actions(List.of("s3:GetObject"))
                .resources(List.of(this.originBucket.getBucketArn() + "/*"))
                .conditions(Map.of(
                        "StringEquals",
                        Map.of("AWS:SourceAccount", this.getAccount()),
                        "ArnLike",
                        Map.of("AWS:SourceArn", "arn:aws:cloudfront::" + this.getAccount() + ":distribution/*")))
                .build());

        S3OriginAccessControl oac = S3OriginAccessControl.Builder.create(this, resourcePrefix + "-OAC")
                .signing(Signing.SIGV4_ALWAYS)
                .build();
        IOrigin origin = S3BucketOrigin.withOriginAccessControl(
                this.originBucket,
                S3BucketOriginWithOACProps.builder().originAccessControl(oac).build());

        // Response headers policy: simpler CSP for static site (no API, no Cognito domain),
        // plus the RUM dataplane and the unauthenticated Cognito identity/STS endpoints the
        // RUM web client needs to send web vitals.
        ResponseHeadersPolicy responseHeadersPolicy = ResponseHeadersPolicy.Builder.create(
                        this, resourcePrefix + "-HeadersPolicy")
                .responseHeadersPolicyName(resourcePrefix + "-headers")
                .comment("Security headers for gateway static site")
                .corsBehavior(ResponseHeadersCorsBehavior.builder()
                        .accessControlAllowCredentials(false)
                        .accessControlAllowHeaders(List.of("*"))
                        .accessControlAllowMethods(List.of("GET", "HEAD", "OPTIONS"))
                        .accessControlAllowOrigins(List.of("*"))
                        .accessControlExposeHeaders(List.of())
                        .accessControlMaxAge(Duration.seconds(600))
                        .originOverride(true)
                        .build())
                .securityHeadersBehavior(ResponseSecurityHeadersBehavior.builder()
                        .contentSecurityPolicy(ResponseHeadersContentSecurityPolicy.builder()
                                .contentSecurityPolicy("default-src 'self'; "
                                        + "script-src 'self' 'unsafe-inline' https://www.googletagmanager.com; "
                                        + "style-src 'self' 'unsafe-inline'; "
                                        + "img-src 'self' data: https://www.google-analytics.com https://www.googletagmanager.com; "
                                        + "font-src 'self'; "
                                        + "connect-src 'self' https://*.google-analytics.com https://*.analytics.google.com https://stats.g.doubleclick.net https://www.googletagmanager.com "
                                        + "https://dataplane.rum.us-east-1.amazonaws.com https://cognito-identity.us-east-1.amazonaws.com https://sts.us-east-1.amazonaws.com; "
                                        + "frame-ancestors 'none'; "
                                        + "form-action 'self';")
                                .override(true)
                                .build())
                        .strictTransportSecurity(ResponseHeadersStrictTransportSecurity.builder()
                                .accessControlMaxAge(Duration.days(365))
                                .includeSubdomains(true)
                                .override(true)
                                .build())
                        .contentTypeOptions(ResponseHeadersContentTypeOptions.builder()
                                .override(true)
                                .build())
                        .frameOptions(ResponseHeadersFrameOptions.builder()
                                .frameOption(HeadersFrameOption.DENY)
                                .override(true)
                                .build())
                        .referrerPolicy(ResponseHeadersReferrerPolicy.builder()
                                .referrerPolicy(
                                        software.amazon.awscdk.services.cloudfront.HeadersReferrerPolicy
                                                .STRICT_ORIGIN_WHEN_CROSS_ORIGIN)
                                .override(true)
                                .build())
                        .xssProtection(ResponseHeadersXSSProtection.builder()
                                .protection(true)
                                .modeBlock(true)
                                .override(true)
                                .build())
                        .build())
                .customHeadersBehavior(ResponseCustomHeadersBehavior.builder()
                        .customHeaders(List.of(
                                ResponseCustomHeader.builder()
                                        .header("Cross-Origin-Opener-Policy")
                                        .value("same-origin")
                                        .override(true)
                                        .build(),
                                ResponseCustomHeader.builder()
                                        .header("Cross-Origin-Embedder-Policy")
                                        .value("require-corp")
                                        .override(true)
                                        .build(),
                                ResponseCustomHeader.builder()
                                        .header("Cross-Origin-Resource-Policy")
                                        .value("same-origin")
                                        .override(true)
                                        .build(),
                                ResponseCustomHeader.builder()
                                        .header("Server")
                                        .value("DIY-Accounting")
                                        .override(true)
                                        .build()))
                        .build())
                .build();

        // CloudFront Function for URL redirects (old www URLs → new sites)
        // Generated by scripts/build-gateway-redirects.cjs from redirects.toml
        var publicDir = Paths.get(props.docRootPath()).toAbsolutePath().normalize();
        var redirectFunctionPath = publicDir.getParent().resolve("redirect-function.js");
        List<FunctionAssociation> functionAssociations = new ArrayList<>();
        if (Files.exists(redirectFunctionPath)) {
            try {
                var code = Files.readString(redirectFunctionPath);
                var redirectFunction = Function.Builder.create(this, resourcePrefix + "-RedirectFunction")
                        .functionName(resourcePrefix + "-redirects")
                        .code(FunctionCode.fromInline(code))
                        .runtime(FunctionRuntime.JS_2_0)
                        .comment("301 redirects for old www.diyaccounting.co.uk URLs")
                        .build();
                functionAssociations.add(FunctionAssociation.builder()
                        .function(redirectFunction)
                        .eventType(FunctionEventType.VIEWER_REQUEST)
                        .build());
                infof("Attached redirect CloudFront Function from %s", redirectFunctionPath);
            } catch (Exception e) {
                infof("Warning: could not read redirect function: %s", e.getMessage());
            }
        } else {
            infof("No redirect function found at %s, skipping", redirectFunctionPath);
        }

        BehaviorOptions defaultBehavior = BehaviorOptions.builder()
                .origin(origin)
                .allowedMethods(AllowedMethods.ALLOW_GET_HEAD_OPTIONS)
                .originRequestPolicy(OriginRequestPolicy.CORS_S3_ORIGIN)
                .viewerProtocolPolicy(ViewerProtocolPolicy.REDIRECT_TO_HTTPS)
                .responseHeadersPolicy(responseHeadersPolicy)
                .functionAssociations(functionAssociations)
                .compress(true)
                .build();

        // CloudWatch log group for access logs
        String logGroupName = "distribution-" + resourcePrefix + "-logs";
        ILogGroup accessLogGroup = ensureLogGroupWithDependency(this, resourcePrefix + "-AccessLogGroup", logGroupName)
                .logGroup();

        // CloudFront distribution
        this.distribution = Distribution.Builder.create(this, resourcePrefix + "-Distribution")
                .defaultBehavior(defaultBehavior)
                .domainNames(props.domainNames())
                .certificate(cert)
                .defaultRootObject("index.html")
                .enableLogging(false) // legacy S3 logging off
                .enableIpv6(true)
                .sslSupportMethod(SSLMethod.SNI)
                .build();

        // CloudFront access logging to CloudWatch Logs
        String distributionArn = Stack.of(this)
                .formatArn(ArnComponents.builder()
                        .service("cloudfront")
                        .region("")
                        .resource("distribution")
                        .resourceName(this.distribution.getDistributionId())
                        .build());

        String deliverySourceName = resourcePrefix + "-dist-logs-src";
        String deliveryDestName = resourcePrefix + "-logs-dest";

        CfnDeliveryDestination logsDestination = new CfnDeliveryDestination(
                this,
                resourcePrefix + "-LogsDestination",
                CfnDeliveryDestinationProps.builder()
                        .name(deliveryDestName)
                        .destinationResourceArn(accessLogGroup.getLogGroupArn())
                        .outputFormat("json")
                        .build());

        CfnDeliverySource logsSource = new CfnDeliverySource(
                this,
                resourcePrefix + "-LogsSource",
                CfnDeliverySourceProps.builder()
                        .name(deliverySourceName)
                        .logType("ACCESS_LOGS")
                        .resourceArn(distributionArn)
                        .build());

        CfnDelivery logsDelivery = new CfnDelivery(
                this,
                resourcePrefix + "-LogsDelivery",
                CfnDeliveryProps.builder()
                        .deliverySourceName(deliverySourceName)
                        .deliveryDestinationArn(logsDestination.getAttrArn())
                        .build());
        logsDelivery.addResourceDependency(logsSource);

        // Deploy static site files to S3 and invalidate distribution
        infof("Using gateway doc root: %s".formatted(publicDir));
        var webDocRootSource = Source.asset(
                publicDir.toString(),
                AssetOptions.builder().assetHashType(AssetHashType.SOURCE).build());
        // The committed lib/rum-config.js is the local placeholder; the bucket's copy is written
        // by the RUM deployment below and must not be overwritten by a later doc-root sync.
        // The extensionless .well-known/oauth-protected-resource gets a binary content type from
        // the sync, so the protected-resource deployment below publishes it as application/json.
        this.webDeployment = BucketDeployment.Builder.create(this, resourcePrefix + "-DeployWebContent")
                .sources(List.of(webDocRootSource))
                .exclude(List.of("lib/rum-config.js", ".well-known/oauth-protected-resource"))
                .destinationBucket(this.originBucket)
                .distribution(distribution)
                .distributionPaths(
                        List.of("/index.html", "/about.html", "/gateway.css", "/lib/*", "/robots.txt", "/sitemap.xml", "/llms.txt", "/llms-full.txt", "/cy/*", "/.well-known/*"))
                .retainOnDelete(true)
                .expires(Expiration.after(Duration.minutes(5)))
                .prune(false)
                .memoryLimit(1024)
                .ephemeralStorageSize(Size.gibibytes(2))
                .build();

        BucketDeployment protectedResourceDeployment = BucketDeployment.Builder.create(
                        this, resourcePrefix + "-DeployProtectedResourceMetadata")
                .sources(List.of(webDocRootSource))
                .exclude(List.of("*"))
                .include(List.of(".well-known/oauth-protected-resource"))
                .contentType("application/json")
                .destinationBucket(this.originBucket)
                .distribution(distribution)
                .distributionPaths(List.of("/.well-known/*"))
                .retainOnDelete(true)
                .prune(false)
                .memoryLimit(1024)
                .ephemeralStorageSize(Size.gibibytes(2))
                .build();
        protectedResourceDeployment.getNode().addDependency(this.webDeployment);

        // CloudWatch RUM: an app monitor fed by an unauthenticated Cognito identity so the
        // browser can call PutRumEvents directly, and a config file written by its own
        // BucketDeployment so no page in the doc root needs editing.
        CfnIdentityPool rumIdentityPool = CfnIdentityPool.Builder.create(this, resourcePrefix + "-RumIdentityPool")
                .allowUnauthenticatedIdentities(true)
                .build();

        Role rumGuestRole = Role.Builder.create(this, resourcePrefix + "-RumGuestRole")
                .assumedBy(new FederatedPrincipal(
                        "cognito-identity.amazonaws.com",
                        Map.of(
                                "StringEquals", Map.of("cognito-identity.amazonaws.com:aud", rumIdentityPool.getRef()),
                                "ForAnyValue:StringLike",
                                        Map.of("cognito-identity.amazonaws.com:amr", "unauthenticated")),
                        "sts:AssumeRoleWithWebIdentity"))
                .build();
        rumGuestRole.addToPolicy(PolicyStatement.Builder.create()
                .actions(List.of("rum:PutRumEvents"))
                .resources(List.of("*"))
                .build());

        CfnIdentityPoolRoleAttachment.Builder.create(this, resourcePrefix + "-RumIdentityPoolRole")
                .identityPoolId(rumIdentityPool.getRef())
                .roles(Map.of("unauthenticated", rumGuestRole.getRoleArn()))
                .build();

        String rumMonitorName = "prod".equals(props.envName()) ? "gateway-web" : "ci-gateway-web";
        CfnAppMonitor rumMonitor = CfnAppMonitor.Builder.create(this, resourcePrefix + "-RumAppMonitor")
                .name(rumMonitorName)
                .domainList(props.domainNames())
                .appMonitorConfiguration(CfnAppMonitor.AppMonitorConfigurationProperty.builder()
                        .sessionSampleRate(1.0)
                        .allowCookies(true)
                        .enableXRay(true)
                        .guestRoleArn(rumGuestRole.getRoleArn())
                        .identityPoolId(rumIdentityPool.getRef())
                        .telemetries(List.of("performance", "errors", "http"))
                        .build())
                .build();

        // CDK resolves the string tokens (monitor id, pool ref, role ARN) inside Source.data
        // at deploy time, so the written file carries the real values, not placeholders.
        String rumConfigScript = "window.__RUM_CONFIG__ = {\"appMonitorId\":\"" + rumMonitor.getAttrId()
                + "\",\"identityPoolId\":\"" + rumIdentityPool.getRef() + "\",\"guestRoleArn\":\""
                + rumGuestRole.getRoleArn() + "\",\"region\":\"us-east-1\",\"sessionSampleRate\":1};";
        BucketDeployment rumConfigDeployment = BucketDeployment.Builder.create(
                        this, resourcePrefix + "-DeployRumConfig")
                .sources(List.of(Source.data("lib/rum-config.js", rumConfigScript)))
                .destinationBucket(this.originBucket)
                .distribution(distribution)
                .distributionPaths(List.of("/lib/rum-config.js"))
                .retainOnDelete(true)
                .prune(false)
                .memoryLimit(1024)
                .ephemeralStorageSize(Size.gibibytes(2))
                .build();
        rumConfigDeployment.getNode().addDependency(this.webDeployment);

        // Read role for Submit's prod console-capture Lambda to render the RUM monitor's metric
        // widgets. The role name is account-global, so only the prod stack creates it. IAM rejects a
        // role ARN principal for a role that does not exist yet, so the trust names the submit-prod
        // account and pins the caller with aws:PrincipalArn.
        if ("prod".equals(props.envName())) {
            Role consoleCaptureRole = Role.Builder.create(this, resourcePrefix + "-ConsoleCaptureRole")
                    .roleName(consoleCaptureRoleName)
                    .assumedBy(new ArnPrincipal(consoleCaptureAccountRootArn)
                            .withConditions(
                                    Map.of("ArnEquals", Map.of("aws:PrincipalArn", consoleCapturePrincipalArn))))
                    .externalIds(List.of(consoleCaptureExternalId))
                    .maxSessionDuration(Duration.hours(1))
                    .build();
            consoleCaptureRole.addToPolicy(PolicyStatement.Builder.create()
                    .actions(List.of("cloudwatch:GetMetricData", "cloudwatch:GetMetricWidgetImage"))
                    .resources(List.of("*"))
                    .build());
            cfnOutput(this, "ConsoleCaptureRoleArn", consoleCaptureRole.getRoleArn());
        }

        // Cross-account metrics link: shares this account's CloudWatch metrics with Submit's
        // us-east-1 monitoring sink, gated on the sink ARN as the redirect function is gated
        // on its file.
        if (!props.metricsSinkArn().isBlank()) {
            CfnLink.Builder.create(this, resourcePrefix + "-MetricsLink")
                    .resourceTypes(List.of("AWS::CloudWatch::Metric"))
                    .labelTemplate("$AccountName")
                    .sinkIdentifier(props.metricsSinkArn())
                    .build();
        } else {
            infof("metricsSinkArn is blank, skipping the cross-account metrics link for %s", props.envName());
        }

        // Outputs
        cfnOutput(this, "DistributionDomainName", this.distribution.getDomainName());
        cfnOutput(this, "DistributionId", this.distribution.getDistributionId());
        cfnOutput(this, "OriginBucketName", this.originBucket.getBucketName());

        infof("GatewayStack %s created for %s", this.getNode().getId(), String.join(", ", props.domainNames()));
    }
}
