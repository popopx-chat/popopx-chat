{-# LANGUAGE DataKinds #-}
{-# LANGUAGE DuplicateRecordFields #-}
{-# LANGUAGE FlexibleContexts #-}
{-# LANGUAGE GADTs #-}
{-# LANGUAGE KindSignatures #-}
{-# LANGUAGE LambdaCase #-}
{-# LANGUAGE NamedFieldPuns #-}
{-# LANGUAGE OverloadedLists #-}
{-# LANGUAGE OverloadedStrings #-}
{-# LANGUAGE PatternSynonyms #-}
{-# LANGUAGE RankNTypes #-}
{-# LANGUAGE ScopedTypeVariables #-}
{-# LANGUAGE NumericUnderscores #-}
{-# LANGUAGE TupleSections #-}
{-# OPTIONS_GHC -fno-warn-ambiguous-fields #-}

module Popopx.Chat where

import Control.Logger.Simple
import Control.Monad
import Control.Monad.Except
import Control.Monad.IO.Unlift
import Data.Bifunctor (bimap, second)
import Data.List (partition, sortOn)
import Data.List.NonEmpty (NonEmpty (..))
import qualified Data.List.NonEmpty as L
import qualified Data.Map.Strict as M
import Data.Maybe (fromMaybe, mapMaybe)
import Data.Text (Text)
import Data.Time.Clock (getCurrentTime, nominalDay)
import Popopx.Chat.Badges (badgeServerCredential, defaultFileSizeLimits)
import Popopx.Chat.Call (supportedCallVRange)
import Popopx.Chat.Controller
import Popopx.Chat.Library.Commands
import Popopx.Chat.Operators
import Popopx.Chat.Operators.PresetNodes (PresetNodeHosts (..))
import Popopx.Chat.Operators.Presets
import Popopx.Chat.Options
import Popopx.Chat.Options.DB
import Popopx.Chat.Protocol
import Popopx.Chat.Store
import Popopx.Chat.Store.Profiles
import Popopx.Chat.Types
import Popopx.Chat.Types.Shared (GroupMemberRole (..))
import Popopx.Chat.Util (shuffle)
import Popopx.Messaging.Agent
import Popopx.Messaging.Agent.Env.SQLite (AgentConfig (..), InitialAgentServers (..), ServerCfg (..), allRoles, createAgentStore, defaultAgentConfig, presetServerCfg)
import Popopx.Messaging.Agent.RetryInterval (RetryInterval (..))
import Popopx.Messaging.Agent.Protocol
import Popopx.Messaging.Agent.Store.Common (DBStore (dbNew))
import qualified Popopx.Messaging.Agent.Store.DB as DB
import Popopx.Messaging.Agent.Store.Entity
import Popopx.Messaging.Agent.Store.Shared (MigrationConfig (..), MigrationConfirmation (..), MigrationError)
import Popopx.Messaging.Client (defaultNetworkConfig)
import qualified Popopx.Messaging.Crypto as C
import Popopx.Messaging.Crypto.Entitlement (entitlementIssuerKeys)
import Popopx.Messaging.Encoding.String (strDecode)
import Popopx.Messaging.Protocol (ProtoServerWithAuth (..), ProtocolType (..), SProtocolType (..), SubscriptionMode (..), UserProtocol)
import qualified Popopx.Messaging.TMap as TM
import qualified UnliftIO.Exception as E
import UnliftIO.STM

-- | The pure default: compiled placeholder nodes only. Anything that starts a real client
-- goes through 'defaultChatConfigWithPresetNodes' with the tables the native library
-- resolved (see Popopx.Chat.Mobile).
defaultChatConfig :: ChatConfig
defaultChatConfig = defaultChatConfigWithPresetNodes (PresetNodeHosts [] [])

defaultChatConfigWithPresetNodes :: PresetNodeHosts -> ChatConfig
defaultChatConfigWithPresetNodes presetHosts =
  ChatConfig
    { agentConfig =
        defaultAgentConfig
          { tcpPort = Nothing, -- agent does not listen to TCP
            tbqSize = 1024
          },
      chatVRange = supportedChatVRange,
      callVRange = supportedCallVRange,
      badgePublicKeys = M.mapKeys fromIntegral entitlementIssuerKeys,
      badgeServiceAddress = Nothing,
      badgeCurrentTime = getCurrentTime,
      badgeRetryInterval = RetryInterval {initialInterval = 30_000000, increaseAfter = 0, maxInterval = 3600_000000},
      badgeConsecutiveRetries = 3,
      badgeDevRequests = False,
      badgeDevRequestInterval = Nothing,
      confirmMigrations = MCConsole,
      -- this property should NOT use operator = Nothing
      -- non-operator servers can be passed via options
      presetServers =
        PresetServers
          { operators =
              [ PresetOperator
                  { operator = Just (operatorPopopxChatWith presetHosts),
                    smp = popopxChatSMPServersWith presetHosts,
                    useSMP = 4,
                    xftp = map (presetServer True) $ L.toList (popopxXFTPServersWith presetHosts),
                    useXFTP = 3,
                    chatRelays = popopxChatRelays,
                    useChatRelays = 3
                  }
              ],
            ntf = _defaultNtfServers,
            netCfg = defaultNetworkConfig
          },
      -- please note: if these servers are changed, this option needs to be split to two,
      -- to have a different set of servers on the receiving end and on the sending end.
      -- To preserve backward compatibility receiving end should update before the sending.
      shortLinkPresetServers = allPresetServersWith presetHosts,
      presetDomains = [],
      tbqSize = 1024,
      maxChats = 5000,
      fileChunkSize = 15780, -- do not change
      xftpDescrPartSize = 14000,
      inlineFiles = defaultInlineFilesConfig,
      autoAcceptFileSize = 0,
      fileSizeLimits = defaultFileSizeLimits,
      showReactions = False,
      showFullLinks = False,
      showReceipts = False,
      logLevel = CLLImportant,
      subscriptionEvents = False,
      hostEvents = False,
      testView = False,
      initialCleanupManagerDelay = 30 * 1000000, -- 30 seconds
      cleanupManagerInterval = 30 * 60, -- 30 minutes
      cleanupManagerStepDelay = 3 * 1000000, -- 3 seconds
      ciExpirationInterval = 30 * 60 * 1000000, -- 30 minutes
      callInvitationTTL = 180, -- 3 minutes, the apps stop ringing for older invitations
      highlyAvailable = False,
      deliveryWorkerDelay = 0,
      deliveryBucketSize = 10000,
      webPreviewConfig = Nothing,
      channelSubscriberRole = GRObserver,
      relayChecksInterval = 15 * 60, -- 15 minutes
      relayInactiveTTL = nominalDay,
      relayRequestRetryInterval = RetryInterval {initialInterval = 5_000000, increaseAfter = 0, maxInterval = 600_000000},
      relayRequestExpiry = (10, nominalDay),
      deviceNameForRemote = "",
      remoteCompression = True,
      updateGroupLinksFromApp = False,
      chatHooks = defaultChatHooks
    }

logCfg :: LogConfig
logCfg = LogConfig {lc_file = Nothing, lc_stderr = True}

createChatDatabase :: ChatDbOpts -> MigrationConfig -> IO (Either MigrationError ChatDatabase)
createChatDatabase chatDbOpts migrationConfig = runExceptT $ do
  chatStore <- ExceptT $ createChatStore (toDBOpts chatDbOpts chatSuffix False chatDBFunctions) migrationConfig
  agentStore <- ExceptT $ createAgentStore (toDBOpts chatDbOpts agentSuffix False []) migrationConfig
  pure ChatDatabase {chatStore, agentStore}

newChatController :: ChatDatabase -> Maybe User -> ChatConfig -> ChatOpts -> Bool -> IO (Either AgentErrorType ChatController)
newChatController
  ChatDatabase {chatStore, agentStore}
  user
  cfg@ChatConfig {agentConfig = aCfg, presetServers, inlineFiles, deviceNameForRemote, confirmMigrations}
  ChatOpts {coreOptions = CoreChatOpts {smpServers, xftpServers, simpleNetCfg, logLevel, logConnections, logServerHosts, logFile, tbqSize, maxChats, deviceName, webPreviewConfig, highlyAvailable, yesToUpMigrations}, optFilesFolder, optTempDirectory, showReactions, showFullLinks, allowInstantFiles, autoAcceptFileSize}
  backgroundMode = do
    let inlineFiles' = if allowInstantFiles || autoAcceptFileSize > 0 then inlineFiles else inlineFiles {sendChunks = 0, receiveInstant = False}
        confirmMigrations' = if confirmMigrations == MCConsole && yesToUpMigrations then MCYesUp else confirmMigrations
        config = cfg {logLevel, showReactions, showFullLinks, tbqSize, maxChats, subscriptionEvents = logConnections, hostEvents = logServerHosts, presetServers = presetServers', inlineFiles = inlineFiles', autoAcceptFileSize, webPreviewConfig, highlyAvailable, confirmMigrations = confirmMigrations'}
    randomPresetServers <- chooseRandomServers presetServers'
    let rndSrvs = L.toList randomPresetServers
        operatorWithId (i, op) = (\o -> o {operatorId = DBEntityId i}) <$> pOperator op
        opDomains = operatorDomains $ mapMaybe operatorWithId $ zip [1 ..] rndSrvs
    agentSMP <- randomServerCfgs "agent SMP servers" SPSMP opDomains rndSrvs
    agentXFTP <- randomServerCfgs "agent XFTP servers" SPXFTP opDomains rndSrvs
    let randomAgentServers = RandomAgentServers {smpServers = agentSMP, xftpServers = agentXFTP}
    servers <- withTransaction chatStore $ \db -> agentServers db config randomPresetServers randomAgentServers
    runExceptT (getSMPAgentClient aCfg {tbqSize} servers agentStore backgroundMode)
      >>= mapM (mkChatController config randomPresetServers randomAgentServers)
    where
      mkChatController config randomPresetServers randomAgentServers smpAgent = do
        currentUser <- newTVarIO user
        currentRemoteHost <- newTVarIO Nothing
        agentAsync <- newTVarIO Nothing
        random <- liftIO C.newRandom
        eventSeq <- newTVarIO 0
        inputQ <- newTBQueueIO tbqSize
        outputQ <- newTBQueueIO tbqSize
        subscriptionMode <- newTVarIO SMSubscribe
        processServiceRequests <- newTVarIO False
        chatLock <- newEmptyTMVarIO
        entityLocks <- TM.emptyIO
        sndFiles <- newTVarIO M.empty
        rcvFiles <- newTVarIO M.empty
        currentCalls <- TM.emptyIO
        localDeviceName <- newTVarIO $ fromMaybe deviceNameForRemote deviceName
        multicastSubscribers <- newTMVarIO 0
        remoteSessionSeq <- newTVarIO 0
        remoteHostSessions <- TM.emptyIO
        remoteHostsFolder <- newTVarIO Nothing
        remoteCtrlSession <- newTVarIO Nothing
        filesFolder <- newTVarIO optFilesFolder
        chatStoreChanged <- newTVarIO False
        deliveryTaskWorkers <- TM.emptyIO
        deliveryJobWorkers <- TM.emptyIO
        relayRequestWorkers <- TM.emptyIO
        badgeWorkers <- TM.emptyIO
        storeReceiptWorkers <- TM.emptyIO
        badgeSeq <- newTVarIO 0
        relayGroupLinkChecksAsync <- newTVarIO Nothing
        webPreviewState <- forM webPreviewConfig $ \_ -> newWebPreviewState
        chatRelayTests <- TM.emptyIO
        expireCIThreads <- TM.emptyIO
        expireCIFlags <- TM.emptyIO
        cleanupManagerAsync <- newTVarIO Nothing
        timedItemThreads <- TM.emptyIO
        chatActivated <- newTVarIO True
        showLiveItems <- newTVarIO False
        encryptLocalFiles <- newTVarIO False
        tempDirectory <- newTVarIO optTempDirectory
        assetsDirectory <- newTVarIO Nothing
        contactMergeEnabled <- newTVarIO True
        pure
          ChatController
            { firstTime = dbNew chatStore,
              currentUser,
              randomPresetServers,
              randomAgentServers,
              currentRemoteHost,
              smpAgent,
              agentAsync,
              chatStore,
              chatStoreChanged,
              random,
              eventSeq,
              inputQ,
              outputQ,
              subscriptionMode,
              processServiceRequests,
              chatLock,
              entityLocks,
              sndFiles,
              rcvFiles,
              currentCalls,
              localDeviceName,
              multicastSubscribers,
              remoteSessionSeq,
              remoteHostSessions,
              remoteHostsFolder,
              remoteCtrlSession,
              config,
              filesFolder,
              deliveryTaskWorkers,
              deliveryJobWorkers,
              relayRequestWorkers,
              badgeWorkers,
              storeReceiptWorkers,
              badgeSeq,
              relayGroupLinkChecksAsync,
              webPreviewState,
              chatRelayTests,
              expireCIThreads,
              expireCIFlags,
              cleanupManagerAsync,
              timedItemThreads,
              chatActivated,
              showLiveItems,
              encryptLocalFiles,
              tempDirectory,
              assetsDirectory,
              logFilePath = logFile,
              contactMergeEnabled
            }
      presetServers' :: PresetServers
      presetServers' = presetServers {operators = operators', netCfg = netCfg'}
        where
          PresetServers {operators, netCfg} = presetServers
          netCfg' = updateNetworkConfig netCfg simpleNetCfg
          operators' = case (smpServers, xftpServers) of
            ([], []) -> operators
            (smpSrvs, []) -> L.map disableSMP operators <> [custom smpSrvs []]
            ([], xftpSrvs) -> L.map disableXFTP operators <> [custom [] xftpSrvs]
            (smpSrvs, xftpSrvs) -> [custom smpSrvs xftpSrvs]
          disableSMP op@PresetOperator {smp} = (op :: PresetOperator) {smp = map disableSrv smp}
          disableXFTP op@PresetOperator {xftp} = (op :: PresetOperator) {xftp = map disableSrv xftp}
          disableSrv :: forall p. NewUserServer p -> NewUserServer p
          disableSrv srv = (srv :: NewUserServer p) {enabled = False}
          custom smpSrvs xftpSrvs =
            PresetOperator
              { operator = Nothing,
                smp = map newUserServer smpSrvs,
                useSMP = 0,
                xftp = map newUserServer xftpSrvs,
                useXFTP = 0,
                chatRelays = [],
                useChatRelays = 0
              }
      randomServerCfgs :: UserProtocol p => String -> SProtocolType p -> [(Text, ServerOperator)] -> [PresetOperator] -> IO (NonEmpty (ServerCfg p))
      randomServerCfgs name p opDomains rndSrvs =
        toJustOrError name $ L.nonEmpty $ agentServerCfgs p opDomains $ concatMap (pServers p) rndSrvs
      agentServers :: DB.Connection -> ChatConfig -> NonEmpty PresetOperator -> RandomAgentServers -> IO InitialAgentServers
      agentServers db ChatConfig {presetServers = PresetServers {ntf, netCfg}, presetDomains, shortLinkPresetServers} presetOps as = do
        users <- getUsers db
        ops <- getUpdateServerOperators db presetOps (null users)
        let opDomains = operatorDomains $ mapMaybe snd ops
        (smp', xftp') <- unzip <$> mapM (getServers ops opDomains) users
        let useServices = M.fromList $ map (\User {agentUserId = AgentUserId uId, clientService} -> (uId, isTrue clientService)) users
            entitlements = M.fromList $ mapMaybe (\User {agentUserId = AgentUserId uId, profile = LocalProfile {localBadge}} -> (uId,) <$> badgeServerCredential localBadge) users
        pure InitialAgentServers {smp = M.fromList (optServers smp' smpServers), xftp = M.fromList (optServers xftp' xftpServers), entitlements, ntf, netCfg, useServices, presetDomains, presetServers = L.toList shortLinkPresetServers}
        where
          optServers :: [(UserId, NonEmpty (ServerCfg p))] -> [ProtoServerWithAuth p] -> [(UserId, NonEmpty (ServerCfg p))]
          optServers srvs overrides_ = case L.nonEmpty overrides_ of
            Just overrides -> map (second $ const $ L.map (presetServerCfg True allRoles Nothing) overrides) srvs
            Nothing -> srvs
          getServers :: [(Maybe PresetOperator, Maybe ServerOperator)] -> [(Text, ServerOperator)] -> User -> IO ((UserId, NonEmpty (ServerCfg 'PSMP)), (UserId, NonEmpty (ServerCfg 'PXFTP)))
          getServers ops opDomains user' = do
            smpSrvs <- getProtocolServers db SPSMP user'
            xftpSrvs <- getProtocolServers db SPXFTP user'
            chatRelays <- getChatRelays db user'
            uss <- groupByOperator' (ops, smpSrvs, xftpSrvs, chatRelays)
            ts <- getCurrentTime
            uss' <- mapM (setUserServers' db user' ts . updatedUserServers) uss
            let auId = aUserId user'
            pure $ bimap (auId,) (auId,) $ useServers as opDomains uss'

chooseRandomServers :: PresetServers -> IO (NonEmpty PresetOperator)
chooseRandomServers PresetServers {operators} =
  forM operators $ \op -> do
    smp' <- opSrvs SPSMP op
    xftp' <- opSrvs SPXFTP op
    pure (op :: PresetOperator) {smp = smp', xftp = xftp'}
  where
    opSrvs :: forall p. UserProtocol p => SProtocolType p -> PresetOperator -> IO [NewUserServer p]
    opSrvs p op = do
      let srvs = pServers p op
          toUse = operatorServersToUse p op
          (enbldSrvs, dsbldSrvs) = partition (\UserServer {enabled} -> enabled) srvs
      if toUse <= 0 || toUse >= length enbldSrvs
        then pure srvs
        else do
          (enbldSrvs', srvsToDisable) <- splitAt toUse <$> shuffle enbldSrvs
          let dsbldSrvs' = map (\srv -> (srv :: NewUserServer p) {enabled = False}) srvsToDisable
          pure $ sortOn server' $ enbldSrvs' <> dsbldSrvs' <> dsbldSrvs
    server' UserServer {server = ProtoServerWithAuth srv _} = srv

toJustOrError :: String -> Maybe a -> IO a
toJustOrError name = \case
  Just a -> pure a
  Nothing -> do
    putStrLn $ name <> ": expected Just, exiting"
    E.throwIO $ userError name
