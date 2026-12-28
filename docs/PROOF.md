# Where each promise is proven

Every line of the [roadmap](ROADMAP.md) that says "done when", and the promises of the days before it,
with the test that would fail if it were no longer true. `make docs-check` fails when a test or a
command named here does not exist.

All of it runs on every push, except what is marked with (drill): those run every Monday
([drills.yml](../.github/workflows/drills.yml)).

## Days 1–9: foundation, edge, accounts

| Promise | Proven by |
|---|---|
| The database refuses what must never be: unbalanced books, impossible trips, two drivers' rows for one car | `make db-verify` |
| Every migration runs on an empty database, and the app starts only on the schema it was built for | `CorePlatformApplicationIT.flywayAppliedEveryMigrationOnStartup`, `OwnMigrationsIT.theAppStartsOnlyOnTheSchemaItWasBuiltFor` |
| Next month's partition is there before the month | `CorePlatformApplicationIT.partitionJobIsScheduledDailyIdempotentAndRecreatesAMissingMonth` |
| Java and Go understand each other, and the pods of the last version too | `LocationGatewayContractTest.oldReaderSurvivesANewField`, `TestOldReaderSurvivesANewField`, `make proto-breaking` |
| Envoy: routes, limits, retries, circuit breakers, forged tokens of every kind, slow senders, no keys yet | `make edge-verify` |
| Numbers and addresses are stored encrypted, passwords as Argon2id | `AuthApiIT.signUpStoresOnlyProtectedPhoneDataAndAnArgon2idHash`, `PiiCipherTest.dataCopiedToAnotherUsersRowDoesNotDecrypt` |
| A stolen refresh token ends the whole login; an app that refreshes twice at once is no thief | `AuthApiIT.refreshRotatesAndReuseAfterTheGraceWindowEndsTheWholeSession`, `AuthApiIT.parallelRefreshesFromOneAppAllGetTheSameNewToken` |
| An address that exists for a few minutes gets no account | `ThrowawayMailTest.addressesForAFewMinutesAreKnown`, `CodesIT.addressesAreCheckedFirst` |
| Nobody learns who has an account | `AuthApiIT.anUnknownPhoneCostsTheSameArgon2idWorkAsAWrongPassword`, `MyAccountIT.nobodyLearnsWhetherThereIsAnAccount` |
| Without Redis whoever is logged in goes on | `AuthApiIT.aRedisOutageIsAQuickRetryable503AndLoggedInUsersKeepWorking` |

## Days 10–16: gateway, positions, monitoring

| Promise | Proven by |
|---|---|
| One socket per account, the newest wins, also when writes overtake each other | `TestANewerSocketOnAnotherPodClosesTheOlderAtTheNextRenewal`, `TestALateWriteOfAnOlderClaimLosesAtOnce` |
| A phone that does not read, sends too much or sends in tiny pieces harms nobody else | `TestASlowReaderIsDisconnectedNotWaitedFor`, `TestTheRateLimitWarnsThenDisconnects`, `TestOversizedAndWrongMessagesCloseTheSocket` |
| Tokens and numbers never reach a log line | `TestMaskHidesTokensAndNumbersInPlainText`, `AuthApiIT.logsNeverContainPhoneNumbersPasswordsOrTokens` |
| A driver is in exactly one hexagon, and a car that jumps is refused, also after a reconnect | `TestTwoSocketsAtOnceLeaveTheDriverInOneCell`, `TestReconnectingDoesNotResetTheCheck` |
| Java and Go name the same hexagons | `HexagonsTest.javaAndGoNameTheSameHexagons`, `TestGoAndJavaNameTheSameHexagons` |
| A frozen Kafka holds up no driver, and only the oldest positions are lost | `TestAFrozenKafkaDelaysNobodyAndLosesOnlyTheOldest` |
| The rider sees the car on any pod, and not a second after the ride | `TestATripAcrossTwoPods`, `TestAStopCountsForAllPodsAndAChangeOfPodsLosesNothing`, `TestAStartAfterTheStopIsRefused` |
| Every alert fires when it should and is quiet when it should be; each has a runbook | `make monitoring-verify` |

## Day 17: clean deploys, maps, drivers

| Promise | Proven by |
|---|---|
| A stopping pod gives each app its own turn to move; none is refused | `TestAStoppingPodMovesTheAppsOneAfterTheOther`, `TestTheTurnsFitIntoTheShutdownTime` |
| With the map frozen a route comes within the time limit | `OsrmIT.frozenItCostsNoMoreThanTheTimeLimitAndThenNothing`, `RouteApiIT.aTripCanBeMeasuredEvenWithoutTheMapService` |
| A suspended driver is off the map at once, logged out, and does not come back | `AdminApiIT.aSuspendedDriverIsLoggedOutAtOnceAndMayStillReadWhy`, `DriverApiIT.aSuspensionWhileTheKeyIsWrittenWins`, `DriverApiIT.theRenewalDoesNotBringASuspendedDriverBack` |
| Nobody drives without an approval | `DriverApiIT.withoutAnApprovalNobodyGoesOnline` |
| Admins are made on the server only, and no decision is without its entry in the audit log | `AdminApiIT.adminsAreCreatedOnTheServerOnly`, `AdminApiIT.theAuditLogNeedsTheTransactionOfTheChange` |

## Day 18: prices, surge, caches

| Promise | Proven by |
|---|---|
| Every changed field of a quote is refused | `QuoteTokensTest.everyChangedFieldIsRefused`, `QuoteApiIT.aChangedOrForeignQuoteBooksNothing` |
| 1,000 people who ask for one route at once are one question to the map | `RouteCacheTest.aThousandPhonesAtOnceAreOneQuestionToTheMap` |
| Without Redis or positions a price still comes, at the normal rate | `QuoteApiIT.whileRedisIsFrozenPricesStillCome`, `SurgeIT.silenceIsNotAShortage` |
| Surge moves in small steps, never above twice the price, and one rider or a few fake drivers do not move it | `SurgeCalculatorTest.thePriceMovesInSmallSteps`, `SurgeCalculatorTest.neverMoreThanTwice`, `SurgeIT.everybodyCountsOnceWhereTheyWereLast` |

## Day 19: booking, trips, events

| Promise | Proven by |
|---|---|
| 100 identical bookings at once are one trip | `BookingIT.aHundredIdenticalBookingsAtOnceAreOneTrip` |
| Every illegal step is refused, tried as a complete table | `TripStatusTest.onlyTheStepsOfTheTableArePossible`, `RideIT.everyIllegalStepIsRefused` |
| The relay is killed again and again: every event arrives, in order for each trip | `OutboxRelayIT.aRelayThatIsKilledAgainAndAgainLosesNothing`, `OutboxRelayIT.whatHappenedFirstComesFirstAndNotWhatStartedFirst` |
| A Kafka that has lost its disk gets the events again, in order, and nobody pays twice | `OutboxRelayIT.whatKafkaHasLostIsSentAgain`, `PaymentsIT.everythingThreeTimesAndOutOfOrderIsOneCharge`, `make events-resend` |
| Somebody else's trip does not exist | `RideIT.otherPeoplesTripsDoNotExist`, `EveryEndpointIT.aTripOfOtherPeopleDoesNotExist` |
| A record nobody can read stops nothing, and can be sent again | `TripPushesIT.aRecordThatCannotBeReadIsPutAside`, `TripPushesIT.aReplayThatBreaksOffLosesNothing` |

## Day 20: finding a driver, PIN, coming back

| Promise | Proven by |
|---|---|
| Many riders around a few drivers: nobody is assigned twice, also without the lock in Redis | `DispatchIT.aCrowdOfRidersAndAFewDrivers`, `DispatchIT.withoutTheLockInRedisADriverStillGetsOneOffer` |
| A whole ride, and one over two gateway pods | `RideIT.aWholeRide`, `TestATripAcrossTwoPods`, `make ride` |
| Five wrong PINs lock the ride | `RideIT.fiveWrongPinsLockTheRide` |
| A pod that dies in the middle of a search is replaced | `DispatchIT.aTripIsTakenOverWhenTheLeaseOfAPodEnds` |
| After a restart of Redis drivers and live positions are back within seconds, and nobody is sent home | `LiveTrackingIT.afterARestartOfRedisDriversAndLivePositionsAreBackInSeconds`, `SilentDriversIT.afterARestartOfRedisNobodyIsSentHome` |

## Day 21: codes, account security

| Promise | Proven by |
|---|---|
| One request, two codes: one to the phone, one to the mailbox; with one way down the other arrives | `CodesIT.oneRequestSendsACodeToThePhoneAndAnotherToTheMailbox`, `CodesIT.withTheMailServerDownTheSmsStillArrives` |
| Kafka, Redis and the logs show no code and no address | `CodesIT.neitherKafkaNorRedisNorTheLogsShowACodeOrAnAddress`, `make audit` |
| A failing provider is replaced by the next, and each code is sent once | `MessagesIT.whenAProviderFailsTheNextOneIsTried`, `MessagesIT.aTicketThatComesTwentyTimesIsSentOnce` |
| A new password, a block or a deletion ends every login at once | `MyAccountIT.aNewPasswordEndsEveryOtherLoginAtOnce`, `AdminApiIT.aBlockedRiderIsOutUntilSomebodyLetsThemInAgain`, `TestALoginThatWasEndedClosesTheSocket` |
| An admin's password alone opens nothing | `AdminApiIT.anAdminsPasswordAloneOpensNothing` |
| A deleted account leaves nothing about the person | `MyAccountIT.aDeletedAccountLeavesNothingAboutThePerson` |

## Day 22: payments, books, history

| Promise | Proven by |
|---|---|
| Every message three times and out of order: one charge, and the books add up | `PaymentsIT.everythingThreeTimesAndOutOfOrderIsOneCharge` |
| Only the provider can say that something is paid | `PaymentsIT.onlyTheProviderCanSayThatSomethingIsPaid`, `WebhookSignatureTest.anythingElseIsForged` |
| While the provider is down rides go on, and afterwards every payment | `PaymentsIT.whileTheProviderIsDownRidesGoOn`, `PaymentsIT.afterALongOutageEveryPaymentGoesOn` |
| Every kind of mistake in the books is found at night | `ReconciliationIT.everyMistakeIsFound` |
| History comes from the copy of the database, and without it from the main one | `ReadReplicaIT.historyComesFromTheCopyAndNobodyCanWriteThere`, `ReadReplicaIT.withoutTheCopyTheMainDatabaseAnswers`, `ReadReplicaProgressTest.aCopyThatWentBackIsNotTrustedUntilItHasCaughtUp` |

## Day 23: safety, tracing

| Promise | Proven by |
|---|---|
| Recorded rides: every dangerous one is found, nobody is asked during a normal one | `RidePlaybackIT.everyDangerousRideIsFound`, `RidePlaybackIT.nobodyIsAskedDuringANormalRide` |
| Another pod goes on where one died | `SafetyIT.anotherPodGoesOnWhereThisOneDied` |
| One ride is one trace | `RideTraceIT.aRideIsOneTrace` |
| Two people who ride again and again, and trips that never moved, are a question for a person | `TripSignalsIT.theSameTwoPeopleAgainAndAgain`, `TripSignalsIT.aTripThatNeverMovedIsAQuestionForAPerson` |

## Day 24: hardening

| Promise | Proven by |
|---|---|
| A new endpoint without an access test fails the build | `EveryEndpointIT.whoeverAddsAnEndpointOrAFieldDecidesWhoMayUseIt` |
| Every endpoint: no token, wrong role, other people's IDs, unknown IDs | `EveryEndpointIT.withoutAGoodTokenThereIsNothing`, `EveryEndpointIT.theWrongRoleGetsNothing`, `EveryEndpointIT.anUnknownIdIsA404ForAdminsToo` |
| Inside, whoever shows no certificate of ours or the wrong name gets nothing | `EncryptedConnectionsIT.whoShowsNoCertificateOrAForeignOneGetsNoAnswer`, `TestOnlyEnvoyAndCorePlatformMayTalkToTheGateway` |
| Keys are changed without logging anybody out | `SigningKeyChangeTest.nobodyIsLoggedOutInAnyStep`, `KeyChangeIT.everybodyIsWrittenAgainAndThenTheOldKeyIsNotNeeded` |
| Production refuses every shortcut of development | `make prod-refuses`, `SafeStartTest.aLoginThatMayDoMoreStopsTheStart` |
| The running stack is attacked and searched for personal data, tokens and keys | `make audit` |
| No secret in files or history, no known hole with a fix | `make secrets-scan`, `make vuln-scan`, `make gateway-vuln` |

## Day 25: load, attacks, outages, backups

| Promise | Proven by |
|---|---|
| With more bookings than it can carry, the rides that are going on still get to their end | `RequestLimitTest.whoeverIsOnARideComesBeforeWhoeverWantsToBeginOne`, `RequestLimitTest.whenRidesHaveToWaitHardlyAnyNewOneBegins`, `DispatchIT.aSearchThatComesLateHoldsNewRidesBack`, `make load-test` (drill) |
| 10,000 phones are connected at the same time | `make load-test` (drill) |
| Four attacks at once: they get nothing, and riders do not notice | `make attacks` |
| A botnet with a new phone and address for each try is turned away before it costs anything | `AuthApiIT.manyFailedLoginsOfEverybodyAskEverybodyForACaptchaBeforeAnyHashing`, `AuthApiIT.triesThatFindNoTimeAreAFloodToo` |
| Each part is killed or frozen while people ride: it recovers by itself, nobody rides twice, no event and no rupee is missing | `make chaos` (drill) |
| After a drill the payment provider's own books hold the same charges as ours, order by order: nobody's card was charged twice | `make chaos`, `make load-test`, `make attacks` (drills) |
| What waited during an outage does not cause the next one | `DispatchIT.anOutageMakesItCarefulAndThenEverybodyIsServed`, `PaceTest.startsWithAFewAndDoublesWhileAllGoesWell` |
| When Redis has forgotten everything, every driver is found again within seconds | `TestARestartDuringARenewalIsNoticedToo`, `TestDeadConnectionsAreNoOutage`, `RedisRoundsTest.aRedisThatRestartsDuringTheWorkIsNotToldThatAllIsWell`, `RedisConfigIT.afterALongOutageItIsBackWithinASecond` |
| Kafka gets a new container while people ride, as in an update: every event is still there, every ride is paid | `make chaos` (drill), `make check` |
| Kafka comes back with an empty disk while people ride: after `make events-resend` every event is there, every ride is paid once, and nothing has to be restarted | `make chaos` (drill), `ListenerStarterIT.aListenerThatMayNotReadForAWhileReadsAgainAndRestsInBetween`, `ListenerStarterIT.everyConsumerOfTheAppHasARealThreadOfItsOwn`, `TestATopicThatIsMadeAgainGetsThePositionsToo` |
| Only notes that can be made again skip the wait for the disk; bookings, rides and money never do | `WithoutWaitingForTheDiskIT.nothingElseGetsThroughWithoutTheDisk`, `WithoutWaitingForTheDiskIT.theGuardWatchesEveryTableButTheLeases` |
| A backup is restored into an empty database, every row is the same, and damage is noticed | `make backup-test` |
| A backup that has quietly stopped is noticed | `BackupAgeIT.withoutAnyBackupTheAgeGrowsFromTheFirstDay`, `BackupAgeIT.theNewestCountsAndOneThatWasNeverRestoredIsNotProven` |

## Repairs of December 2026

An audit of the finished platform looked for what the tests did not. Each thing it found has a test now.

| Promise | Proven by |
|---|---|
| Whoever calls for help is heard, also after their first case was closed, and when the other side has called before | `SafetyIT.whoCallsAgainAfterTheCaseWasClosedGetsSomebodyAgain` |
| Nobody deletes their account while a case about their ride is open, or while a trip is unpaid | `SafetyIT.nobodyDeletesTheirAccountWhileSomebodyMayBeInDanger`, `PaymentsIT.whoOwesATripDoesNotDeleteTheirAccount` |
| "Pay again" alone opens no new booking | `PaymentsIT.aDeclinedPaymentIsPaidBeforeTheNextTrip` |
| A refund that the bank called failed and paid after all does not go out twice; if it does, somebody hears of it | `PaymentsIT.aRefundThatWasOnlySlowIsNotPaidTwice`, `PaymentsIT.beforeARefundGoesOutAgainTheProviderIsAskedAboutTheFirst`, `PaymentsIT.aRefundThatWentOutTwiceIsReported` |
| A refund that the bank keeps refusing is seen, and can be sent again | `PaymentsIT.aRefundThatNobodySendsAnyMoreIsSeenAndSentAgain` |
| After a restore nobody pays a second time for the same ride | `PaymentsIT.afterARestoreNobodyPaysASecondTime`, `PaymentOrderTest.theSameOrderHasTheSameIdForEver` |
| A ride whose news was lost is paid all the same | `PaymentsIT.aTripWithoutAPaymentIsFound` |
| One call to the provider that hangs holds up no other payment | `PaymentsIT.aCallThatHangsHoldsNobodyUp` |
| "I am here" from somewhere else earns no fee | `PaymentsIT.waitingSomewhereElseEarnsNothing`, `CancellationFeesTest.nearIsAcrossTheCrossingAndNotInTheNextStreet` |
| A day after the ride a driver no longer knows the door | `HistoryIT.aDayLaterADriverOnlySeesThePartOfTheTown` |
| Support can complete a ride that was driven, and it is paid | `AdminTripIT.aRideThatWasDrivenCanBeCompleted` |
| An outage of the database logs nobody out | `AuthApiIT.anOutageOfTheDatabaseUsesNoTokenUp` |
| A dead connection to Redis is replaced, and a Redis that is full or cut off means "try again", not "our mistake" | `RedisConfigIT.afterTheBreakerHasOpenedThereIsANewConnection`, `RedisConfigIT.whatWasOnItsWayFailsLikeInAnyOutage`, `OutagesTest.whatIsDifferentInAMomentIsAnOutage` |
| A gateway that is back after a while is used at once | `GatewayClientIT.aPodThatWasAwayIsUsedAgainAtOnce` |
| When one gateway has stopped, another one shows the rider where the car is | `GatewayClientIT.thePositionIsSwitchedOnByAnyPodThatIsThere` |
| Whoever signed up while Redis was away is found | `UserIdBloomFilterTest.whoSignedUpWhileRedisWasAwayIsAddedLater` |
| No name with invisible characters, and no sign-up for a city without service | `NameTest.nothingInvisible`, `AuthApiIT.thereIsNoSignUpForACityWeDoNotServe` |
| A driver who goes offline gives an open offer back at once | `DispatchIT.whoGoesOfflineGivesTheOfferBack` |
| Refreshing a login has a limit of its own, so that thousands of phones behind one address do not throw each other out | `make edge-verify` |

## Not proven here, and why

- **Real text messages, payments and masked calls:** they cost money and need a registered company. Each is behind an interface with a stand-in, and production does not start with a stand-in unless told to.
- **500 bookings a second:** the goal for the whole platform needs more machines than one. What one small machine does is in [Load, attacks, outages](DESIGN.md#load-attacks-outages).
- **A second Kafka or Redis taking over:** one of each runs here. Tested is what the services do while it is away.
- **A public certificate:** needs a domain.
- **An attack by somebody else:** all tests are our own.
