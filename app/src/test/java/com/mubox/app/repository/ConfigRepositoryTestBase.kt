package com.mubox.app.repository

import com.google.gson.Gson
import com.mubox.app.model.Outbound
import com.mubox.app.model.RuleSet
import com.mubox.app.model.RuleSetConfig
import com.mubox.app.utils.parser.Base64Parser
import com.mubox.app.utils.parser.ClashYamlParser
import com.mubox.app.utils.parser.NodeLinkParser
import com.mubox.app.utils.parser.SingBoxParser
import com.mubox.app.utils.parser.SubscriptionManager

@Suppress("TooManyFunctions")
abstract class ConfigRepositoryTestBase {
    protected val gson = Gson()

    protected val nodeLinkParser = NodeLinkParser(gson)

    protected val subscriptionManager = SubscriptionManager(
        listOf(
            SingBoxParser(gson),
            ClashYamlParser(),
            Base64Parser { nodeLinkParser.parse(it) }
        )
    )

    // Virtual declarations keep split class logic callable across files.
    protected abstract fun invokeAppliedRemoteRuleSetFilter(
        ruleSets: List<RuleSet>,
        validRuleSets: List<RuleSetConfig>
    ): List<RuleSet>

    protected abstract fun bestvmrDnsOverrideJson(): String

    protected abstract fun bestvmrNodeOutbound(): Outbound

    abstract fun testStableNodeIdConsistency()

    abstract fun testStableNodeIdDifferentInputs()

    abstract fun testStableNodeIdSpecialCharacters()

    abstract fun testBuildConfigWithOutboundsPreservesExistingProfileSettings()

    abstract fun testStableNodeIdEmptyInputs()

    abstract fun testStableNodeIdUnicodeCharacters()

    abstract fun testStableNodeIdCacheEfficiency()

    abstract fun testExtractSubscriptionUrlFromHtml()

    abstract fun testLooksLikeHtmlSubscriptionPageDoesNotTrustContentTypeAloneForYamlBody()

    abstract fun testLooksLikeHtmlSubscriptionPageDoesNotTrustContentTypeAloneForBase64Body()

    abstract fun testLooksLikeHtmlSubscriptionPageByBodyPrefix()

    abstract fun testLooksLikeHtmlSubscriptionPageByHtmlTagPrefixEvenWhenContentTypeIsTextHtml()

    abstract fun testExtractSubscriptionHost()

    abstract fun testLooksLikeSubscriptionUrlForImportAcceptsSubscriptionApiUrl()

    abstract fun testLooksLikeSubscriptionUrlForImportAcceptsPortedSubscriptionApiUrl()

    abstract fun testLooksLikeSubscriptionUrlForImportRejectsHttpProxyLink()

    abstract fun testPrioritizeUserAgentsWithPreferredValue()

    abstract fun testPrioritizeUserAgentsWithoutPreferredValue()

    abstract fun testFilterCircuitBrokenUserAgents()

    abstract fun testFilterCircuitBrokenUserAgentsFallsBackWhenAllBlocked()

    abstract fun testBuildSubscriptionAttemptUserAgentsKeepsRememberedUserAgentFirst()

    abstract fun testResolveSubscriptionUpdateBudgetSecondsFallsBackToDefaultWhenNonPositive()

    abstract fun testResolveSubscriptionAttemptTimeoutBudgetCapsPerAttemptTimeout()

    abstract fun testResolveSubscriptionAttemptTimeoutBudgetRoundsUpRemainingBudget()

    abstract fun testResolveSubscriptionAttemptTimeoutBudgetReturnsNullWhenBudgetExhausted()

    abstract fun testSubscriptionContentLengthLimitAllowsUnknownOrBoundedLength()

    abstract fun testSubscriptionContentLengthLimitRejectsOversizedLength()

    abstract fun testResolveSubscriptionUpdateStageMapsKnownStages()

    abstract fun testBatchUpdateResultAggregatesMixedSubscriptionResults()

    abstract fun testResolveAppRuleOutboundModeDefaultsToProxy()

    abstract fun testResolveAppRuleOutboundModeKeepsExplicitMode()

    abstract fun testShouldRecordSubscriptionNetworkFailureForConnectException()

    abstract fun testShouldRecordSubscriptionNetworkFailureForTimeoutException()

    abstract fun testShouldRecordSubscriptionNetworkFailureForParseError()

    abstract fun testShouldStopSubscriptionFallbackForHtmlInfoPage()

    abstract fun testShouldStopSubscriptionFallbackForHttp429()

    abstract fun testShouldNotStopSubscriptionFallbackForOrdinaryParseFailureOrOtherHttpErrors()

    // 订阅条件请求缓存（item 1/6）：ETag / 304 / 内容哈希纯函数分支。
    abstract fun testSubscriptionCacheKeyIsStableForSameUrl()

    abstract fun testSubscriptionCacheKeyDiffersForDifferentUrls()

    abstract fun testSubscriptionContentHashMatchesKnownSha256Vector()

    abstract fun testBuildSubscriptionConditionalHeadersSendsStoredValidators()

    abstract fun testBuildSubscriptionConditionalHeadersSkipsBlankValidators()

    abstract fun testBuildSubscriptionConditionalHeadersStripsCrLf()

    abstract fun testIsSubscriptionContentUnchangedMatchesStoredHash()

    abstract fun testIsSubscriptionContentUnchangedRejectsDifferentBody()

    abstract fun testIsSubscriptionContentUnchangedRejectsMissingHash()

    abstract fun testResolveSubscriptionCacheStateAfterAttemptKeepsPreviousValidatorsWhenResponseHasNone()

    abstract fun testResolveSubscriptionCacheStateAfterAttemptPrefersNewValidators()

    abstract fun testResolveSubscriptionCacheStateAfterAttemptReturnsNullWhenNothingStored()

    abstract fun testBuildBootstrapDnsRulesOnlyTargetsResolverDomains()

    abstract fun testBuildBootstrapDnsRulesSkipsIpAndLocalAddresses()

    abstract fun testBuildBootstrapDnsRulesStripsPortFromBareHostAddress()

    abstract fun testDnsOverrideReplacesServersPrependsRulesAndOverridesTopLevelFields()

    abstract fun testDnsOverrideKeepsBlankTopLevelFieldsAndAllowsFalseBooleans()

    abstract fun testDnsOverrideServerRuleDefaultsToRouteAction()

    abstract fun testDnsOverrideRuleStringFieldsParseAsLists()

    abstract fun testDnsOverrideAcceptsFullConfigDnsWrapper()

    abstract fun testDnsOverrideCompatibilityWarningDetectsLegacyFieldsAndImplicitRouteAction()

    abstract fun testDnsOverrideCompatibilityWarningDetectsMissingServerAndGlobalRule()

    abstract fun testDnsOverrideCompatibilityWarningDetectsInvalidJson()

    abstract fun testDnsOverrideCompatibilityWarningDetectsLegacyAddressResolver()

    abstract fun testDnsOverrideCompatibilityWarningAcceptsCurrentMatchers()

    abstract fun testDnsOverrideCompatibilityWarningIgnoresLatestFormat()

    abstract fun testLocalDnsWithFullDnsOverrideRoutesNodeDomainToPrivateDns()

    abstract fun testDnsOverrideDomainRuleAppliesToOutboundDomainResolver()

    abstract fun testOutboundDomainResolverDnsRulesProtectNodeDomainFromFakeIp()

    abstract fun testOutboundDomainResolverDnsRulesSkipIpAndFakeIpResolver()

    abstract fun testDefaultDomainResolverUsesBootstrapDnsForNodeDomains()

    abstract fun testDnsOverrideWinsOverBootstrapDefaultDomainResolver()

    abstract fun testDefaultOutboundDomainResolverAppliesServerAddressStrategy()

    abstract fun testDnsOverrideDomainResolverKeepsServerAddressStrategyWhenRuleHasNoStrategy()

    abstract fun testDnsOverrideCatchAllRuleWinsOverBootstrapDefaultDomainResolver()

    abstract fun testDnsOverrideOutboundAnyRuleWinsOverBootstrapDefaultDomainResolver()

    abstract fun testDnsOverrideSpecificOutboundRuleOnlyAppliesMatchingOutbound()

    abstract fun testDnsOverrideNodeDomainResolverSkipsAutomaticProxyDetour()

    abstract fun testNormalizeLocalDnsReplacesLegacyLocalValue()

    abstract fun testNormalizeLocalDnsReplacesBlankValue()

    abstract fun testNormalizeLocalDnsKeepsNumericAddress()

    abstract fun testNormalizeLocalDnsRejectsBareDomainAddress()

    abstract fun testNormalizeRemoteDnsReplacesBlankValue()

    abstract fun testNormalizeRemoteDnsKeepsCloudflareIpDoh()

    abstract fun testNormalizeRemoteDnsKeepsCloudflareIpv6Doh()

    abstract fun testNormalizeRemoteDnsKeepsNonCloudflareIpDoh()

    abstract fun testBuildDnsResolverForDomainUrlReturnsBootstrapResolver()

    abstract fun testBuildDnsResolverForIpUrlReturnsNull()

    abstract fun testBuildDnsResolverForLocalValueReturnsNull()

    abstract fun testSubscriptionManagerPreservesTlsCertificateFromYamlImport()

    abstract fun testSubscriptionManagerDoesNotTreatTlsCertificateAsNodeLink()

    abstract fun testSubscriptionManagerPreservesJsonTlsCertificateFields()

    abstract fun testSubscriptionManagerParsesYamlImportWithMultipleNodes()

    abstract fun testBuildUdpDnsServerFromNumericAddressUsesPort53()

    abstract fun testBuildDnsServerPreservesDomainResolverInJson()

    abstract fun testBuildDynamicDnsServersDeduplicatesSameDetour()

    abstract fun testBuildDynamicDnsServersIncludesDifferentDetours()

    abstract fun testBuildDynamicDnsServerTagIsStableForSameDetour()

    abstract fun testBuildDynamicDnsServerTagDiffersForDifferentDetours()

    abstract fun testBuildDynamicDnsServerUsesGivenDetour()

    abstract fun testBuildDynamicDnsServersUsesRemoteDnsWithDetourForEchRouteTag()

    abstract fun testBuildDynamicRemoteDnsServerForProxyDetourCarriesDetour()

    abstract fun testBuildDynamicRemoteDnsServerKeepsRemoteDnsForEchDetour()

    abstract fun testBuildFakeIpDnsServerForTestIncludesRangesForFakeIpTransport()

    abstract fun testBuildFakeIpDnsServerForTestPreservesCustomIpv4AndIpv6Ranges()

    abstract fun testBuildFakeIpDnsServerForTestRecoversNullRange()

    abstract fun testDnsServerTagForRouteTagUsesDynamicServerWhenFakeDnsDisabled()

    abstract fun testDnsServerTagForRouteTagUsesDynamicServerWhenFakeDnsEnabled()

    abstract fun testDnsServerTagForProxyUsesProxyServerWhenFakeDnsEnabled()

    abstract fun testDnsRouteToProxyUsesProxyDnsForIpQueriesWhenFakeDnsEnabled()

    abstract fun testDnsRouteToProxyReturnsProxyDnsRuleWhenFakeDnsEnabled()

    abstract fun testDnsRouteToNonDirectReturnsSpecificDnsRuleWhenFakeDnsEnabled()

    abstract fun testDnsRouteToDirectOnlyRoutesIpQueriesToLocalDns()

    abstract fun testNormalizeRuleSetUrlAddsRawPrefixForGithubPathOnlyUrl()

    abstract fun testNormalizeRuleSetUrlAddsRawPrefixForLeadingSlashGithubPathOnlyUrl()

    abstract fun testNormalizeRuleSetForSaveNormalizesRemoteRuleSetUrl()

    abstract fun testRuleSetDnsOrderMatchesPersistedOrder()

    abstract fun testUserDnsRulePriorityMatchesRouteOrder()

    abstract fun testRouteRulesDoNotInjectGoogleOverride()

    abstract fun testDnsServerTagForFallbackProxyUsesProxyServer()

    abstract fun testDnsServerTagForFallbackProxyUsesDynamicServerWhenFakeDnsEnabled()

    abstract fun testDnsServerTagForFakeIpExcludeDomainUsesDynamicServerWhenFakeDnsEnabled()

    abstract fun testResolveRouteModeForRuleSetUsesProxyDefault()

    abstract fun testResolveRouteModeForAppGroupUsesDirectDefault()

    abstract fun testResolveRouteModeForCustomRuleUsesLegacyOutboundDefault()

    abstract fun testResolveOutboundSemanticDirect()

    abstract fun testResolveOutboundSemanticBlock()

    abstract fun testResolveOutboundSemanticProxy()

    abstract fun testResolveOutboundSemanticNodeValid()

    abstract fun testResolveOutboundSemanticNodeInvalid()

    abstract fun testResolveOutboundSemanticProfileValid()

    abstract fun testResolveOutboundSemanticProfileInvalid()

    abstract fun testBuildProfileRouteGroupOutboundsCreatesNestedAutoStructure()

    abstract fun testApplySelectorSafeOutboundsKeepsUrlTestDefaultNull()

    abstract fun testBuildAppRoutingRulesUsesSemanticRejectForBlockRule()

    abstract fun testResolveDnsStrategyClampsIpv4OnlyMode()

    abstract fun testResolveDnsStrategyClampsIpv6OnlyMode()

    abstract fun testResolveDnsStrategyPrefersIpv6InPreferMode()

    abstract fun testBuildQuicBlockRuleReturnsEmptyWhenBlockQuicDisabled()

    abstract fun testBuildQuicBlockRuleRejectsUdp443AtEntryWhenBlockQuicEnabled()

    // A1：QUIC 拒绝规则位于 TUN 53 端口劫持与 sniff 之间（开关开）；开关关时
    // sniff 紧跟 TUN 53 劫持，顺序与旧版一致。
    abstract fun testQuicBlockRuleSitsBetweenTunDnsHijackAndSniffWhenBlockQuicEnabled()

    // A2：sniff 规则带 timeout="35ms" + sniffer=[tls,http,quic]。
    abstract fun testSniffRuleUsesThirtyFiveMsTimeoutAndLimitedSniffers()

    // B3：Play 专线 DNS 规则把 27 项域名强制走远程 DNS。
    abstract fun testGooglePlayProtectionDnsRuleRoutesPlayDomainsToRemoteDns()

    // B3：智能分流下 Play 域名/包名强制走代理；全局模式不生成；用户已占用的
    // 包名不重复生成；非 VPN 抓包模式只生成域名规则。
    abstract fun testGooglePlayRouteRulesForcePlayToProxyInRuleMode()

    abstract fun testBuildTunFakeIpDnsRuleReturnsEmptyWhenFakeDnsDisabled()

    abstract fun testBuildTunFakeIpDnsRuleRoutesTunAaaaAndAWhenFakeDnsEnabled()

    abstract fun testBuildEchDnsRulesRoutesHttpsQueryServerNameToGivenDnsServer()

    abstract fun testBuildEchAwareHttpsSvcbRulesRoutesEchBeforeRejectWhenBlockQuicEnabled()

    abstract fun testResolveActiveEchDnsServerRequiresActiveNode()

    abstract fun testResolveActiveEchDnsServerFallsBackToUniqueEchResolver()

    abstract fun testNeedsLegacyEchDnsRepairWhenResolverMetadataMissing()

    abstract fun testResolveDefaultRouteDomainResolverUsesBootstrapAlways()

    abstract fun testResolveRunDnsFinalServerUsesStableRemoteWhenGlobalProxyAndFakeDnsEnabled()

    abstract fun testResolveRunDnsFinalServerUsesProxyDetourWhenRuleProxyAndFakeDnsEnabled()

    abstract fun testResolveProxyDnsDetourTagKeepsSelectorAcrossNodeSwitch()

    abstract fun testResolveProxyDnsDetourTagKeepsSelectorForUrlTest()

    abstract fun testBypassLanRulesUseIpIsPrivate()

    abstract fun testHijackDnsRulesCatchTunDnsPortBeforeProtocolSniffing()

    abstract fun testRoutingModeGlobalProxySkipsProfileRuleSetRouteRules()

    abstract fun testGlobalProxyDnsFinalUsesRemoteServerWhenFakeDnsEnabled()

    abstract fun testBypassLanRulesDisabledWhenSettingOff()

    abstract fun testMulticastRejectRulesCoverIpv4AndIpv6WhenDualStack()

    abstract fun testMulticastRejectRulesFollowIpVersionMode()

    abstract fun testAppliedRemoteRuleSetFilterIncludesEnabledRemoteRuleSet()

    abstract fun testAppliedRemoteRuleSetFilterExcludesDisabledRemoteRuleSet()

    abstract fun testAppliedRemoteRuleSetFilterExcludesRemoteRuleSetOutsideValidTags()

    abstract fun testAppliedRemoteRuleSetFilterExcludesLocalRuleSet()

    abstract fun testAtomicTextWriteReplacesExistingFileAndCleansTempFiles()

    abstract fun testAtomicTextWriteDoesNotUseSharedFixedTempPath()

    abstract fun testDetectRuleSetRuleTypeIpRules()

    abstract fun testDetectRuleSetRuleTypeDomainRules()

    abstract fun testDetectRuleSetRuleTypeMixedRules()

    abstract fun testDetectRuleSetRuleTypeWithIpCidrPrefix()

    abstract fun testDetectRuleSetRuleTypeWithDomainPrefix()

    abstract fun testDetectRuleSetRuleTypeIpv6Rules()

    abstract fun testDetectRuleSetRuleTypeEmptyFile()

    abstract fun testDetectRuleSetRuleTypeOnlyComments()

    abstract fun testDetectRuleSetRuleTypeUsesGeositeTagForBinaryRuleSet()

    abstract fun testDetectRuleSetRuleTypeKeepsUnknownBinaryAsUnknownWithoutTagHint()

    protected abstract fun createTempRuleSetBytes(content: ByteArray): java.io.File

    protected abstract fun createTempRuleSetFile(content: String): java.io.File

    abstract fun testSanitizeInjectedDnsServerForcesDetourOnUdpWithoutDetour()

    abstract fun testSanitizeInjectedDnsServerPreservesExistingDetour()

    abstract fun testSanitizeInjectedDnsServerSkipsFakeip()

    abstract fun testSanitizeInjectedDnsServerSkipsDirectTaggedServer()
}
