{-# LANGUAGE DataKinds #-}
{-# LANGUAGE DuplicateRecordFields #-}
{-# LANGUAGE FlexibleInstances #-}
{-# LANGUAGE GADTs #-}
{-# LANGUAGE LambdaCase #-}
{-# LANGUAGE NamedFieldPuns #-}
{-# LANGUAGE OverloadedLists #-}
{-# LANGUAGE OverloadedStrings #-}
{-# LANGUAGE ScopedTypeVariables #-}
{-# LANGUAGE StandaloneDeriving #-}
{-# LANGUAGE TypeApplications #-}
{-# OPTIONS_GHC -Wno-orphans #-}
{-# OPTIONS_GHC -fno-warn-ambiguous-fields #-}

module OperatorTests (operatorTests) where

import Data.Bifunctor (second)
import qualified Data.List.NonEmpty as L
import Popopx.Chat
import Popopx.Chat.Controller (ChatConfig (..), PresetServers (..))
import Popopx.Chat.Operators
import Popopx.Chat.Operators.Presets
import Popopx.Chat.Protocol (RelayProfile (..), mkRelayProfile)
import Popopx.Chat.Types
import Popopx.Messaging.Agent.Env.SQLite (ServerCfg (..), ServerRoles (..), allRoles)
import Popopx.Messaging.Agent.Store.Entity
import Popopx.Messaging.Encoding.String
import Popopx.Messaging.Protocol
import Test.Hspec

operatorTests :: Spec
operatorTests = describe "managing server operators" $ do
  validateServersTest
  updatedServersTest
  perServerRolesTest

validateServersTest :: Spec
validateServersTest = describe "validate user servers" $ do
  -- popopxChatRelays presets relay1.example.invalid (see Operators/Presets.hs), so a fixture built from the
  -- shipped presets already carries an enabled chat relay and yields no USWNoChatRelays. The warning
  -- reappears wherever the relay is gone: removed explicitly (invalidNoChatRelays) or disabled along
  -- with its operator (invalidDisabledOp), because the relay belongs to that operator.
  it "should pass valid user servers" $ validateUserServers [valid] [] `shouldBe` ([], [])
  it "should fail without servers" $ do
    validateUserServers [invalidNoServers] [] `shouldBe` ([USENoServers aSMP Nothing], [USWNoNamesServers Nothing])
    validateUserServers [invalidDisabled] [] `shouldBe` ([USENoServers aSMP Nothing], [USWNoNamesServers Nothing])
    validateUserServers [invalidDisabledOp] [] `shouldBe` ([USENoServers aSMP Nothing, USENoServers aXFTP Nothing], [USWNoChatRelays Nothing, USWNoNamesServers Nothing])
  it "should fail without servers with storage role" $ do
    validateUserServers [invalidNoStorage] [] `shouldBe` ([USEStorageMissing aSMP Nothing], [])
  it "should fail with duplicate host" $ do
    validateUserServers [invalidDuplicateSrv] []
      `shouldBe` ( [ USEDuplicateServer aSMP "smp://GYmDvDVmz-XbdSXaILfFj3hQNbwQRB-6jk7fq1hrTJU=@smp1.example.invalid,sasfftgfnmbvgjejmq5622ch4hwflyg4louluoefdpohmzhjmzu6izxg.onion:443" "smp1.example.invalid",
                     USEDuplicateServer aSMP "smp://abcd@smp1.example.invalid" "smp1.example.invalid"
                   ],
                   []
                 )
  it "should warn without chat relays" $
    validateUserServers [invalidNoChatRelays] [] `shouldBe` ([], [USWNoChatRelays Nothing])
  it "should allow duplicate chat relay name" $
    validateUserServers [duplicateChatRelayName] [] `shouldBe` ([], [])
  it "should fail with duplicate chat relay address" $ do
    validateUserServers [invalidDuplicateChatRelayAddress] []
      `shouldBe` ( [ USEDuplicateChatRelayAddress "chat_relay_4" duplicateAddr,
                     USEDuplicateChatRelayAddress "chat_relay_5" duplicateAddr
                   ],
                   []
                 )
  where
    aSMP = AProtocolType SPSMP
    aXFTP = AProtocolType SPXFTP

updatedServersTest :: Spec
updatedServersTest = describe "validate user servers" $ do
  -- one preset operator: Flux is not a preset operator of this fork (Operators/Presets.hs),
  -- so groupByOperator' yields it plus the group of servers that belong to no operator.
  it "adding preset operators on first start" $ do
    let ops' :: [(Maybe PresetOperator, Maybe AServerOperator)] =
          updatedServerOperators operators []
    length ops' `shouldBe` 1
    all addedPreset ops' `shouldBe` True
    let ops'' :: [(Maybe PresetOperator, Maybe ServerOperator)] =
          saveOps ops' -- mock getUpdateServerOperators
    uss <- groupByOperator' (ops'', [], [], []) -- no stored servers or relays
    length uss `shouldBe` 2
    [op1, op2] <- pure $ map updatedUserServers uss
    [p1] <- pure operators -- presets
    sameServers p1 op1
    sameRelays p1 op1
    null (servers' SPSMP op2) `shouldBe` True
    null (servers' SPXFTP op2) `shouldBe` True
    null (chatRelays' op2) `shouldBe` True
  it "adding preset operators and assigning servers to operator for existing users" $ do
    let ops' = updatedServerOperators operators []
        ops'' = saveOps ops'
    uss <-
      groupByOperator'
        ( ops'',
          saveSrvs $ take 3 popopxChatSMPServers <> [newUserServer "smp://abcd@smp.example.im"],
          saveSrvs $ map (presetServer True) $ L.toList popopxXFTPServers,
          saveRelays $ take 2 popopxChatRelays <> [newChatRelay (mkRelayProfile "custom_relay" Nothing) ["example.im"] customRelayAddr]
        )
    [op1, op2] <- pure $ map updatedUserServers uss
    [p1] <- pure operators -- presets
    sameServers p1 op1
    sameRelays p1 op1
    map srvHost' (servers' SPSMP op2) `shouldBe` [["smp.example.im"]]
    null (servers' SPXFTP op2) `shouldBe` True
    map relayName' (chatRelays' op2) `shouldBe` ["custom_relay"]
  -- What every app start does with what the previous start stored. `Chat.hs` calls the unchecked
  -- `setUserServers'`, so a preset row that comes back as DBNew reaches `insertProtocolServer` a second
  -- time and SQLite aborts the store with UNIQUE(user_id, host, port) on protocol_servers: the launch
  -- after the one that stored the row dies before the interface appears. A preset row can only come
  -- back as DBNew if `groupByOperator'` filed its stored copy under a different operator, which is what
  -- happens to a host outside that operator's `serverDomains`.
  it "storing every preset server leaves nothing to add on the next start" $ do
    let ops'' = saveOps (updatedServerOperators operators [])
        storedSMP = saveSrvs popopxChatSMPServers
        storedXFTP = saveSrvs $ map (presetServer True) $ L.toList popopxXFTPServers
    uss <- groupByOperator' (ops'', storedSMP, storedXFTP, [])
    let nextStart = map updatedUserServers uss
        newSMP = filter isNewServer $ concatMap (servers' SPSMP) nextStart
        newXFTP = filter isNewServer $ concatMap (servers' SPXFTP) nextStart
    -- counts: AUserServer has no Eq instance, so the rows themselves cannot be compared
    (length newSMP, length newXFTP) `shouldBe` (0, 0)
    map srvHost' newSMP `shouldBe` []
  where
    addedPreset = \case
      (Just PresetOperator {operator = Just op}, Just (ASO SDBNew op')) -> operatorTag op == operatorTag op'
      _ -> False
    saveOps = zipWith (\i -> second ((\(ASO _ op) -> op {operatorId = DBEntityId i}) <$>)) [1 ..]
    saveSrvs = zipWith (\i srv -> srv {serverId = DBEntityId i}) [1 ..]
    saveRelays = zipWith (\i relay -> relay {chatRelayId = DBEntityId i}) [1 ..]
    sameServers preset op = do
      map srvHost (pServers SPSMP preset) `shouldBe` map srvHost' (servers' SPSMP op)
      map srvHost (pServers SPXFTP preset) `shouldBe` map srvHost' (servers' SPXFTP op)
    sameRelays PresetOperator {chatRelays = presetRelays} op =
      map chatRelayAddress presetRelays `shouldBe` map relayAddr' (chatRelays' op)
    srvHost' (AUS _ s) = srvHost s
    isNewServer :: AUserServer p -> Bool
    isNewServer (AUS SDBNew _) = True
    isNewServer _ = False
    relayAddr' (AUCR _ r) = chatRelayAddress r
    relayName' (AUCR _ UserChatRelay {relayProfile = RelayProfile {displayName}}) = displayName
    PresetServers {operators} = presetServers defaultChatConfig
    customRelayAddr = either error id $ strDecode "https://relay.example.im/r#Pz9qz7ZVljMofoRxiDDpL_w2DZSazK8IgafxqnWKv6Y"

perServerRolesTest :: Spec
perServerRolesTest = describe "per-server roles" $ do
  describe "agentServerCfgs resolution" $ do
    it "self-hosted server keeps its per-server roles" $
      case agentServerCfgs SPSMP opDomains [selfHostedSMP (ServerRolesOverride (Just True) (Just False) (Just True))] of
        [ServerCfg {operator, roles}] -> do
          operator `shouldBe` Nothing
          rolesTuple roles `shouldBe` (True, False, True)
        cfgs -> expectationFailure $ "expected one self-hosted ServerCfg, got: " <> show cfgs
    it "self-hosted server without roles falls back to default roles" $
      case agentServerCfgs SPSMP opDomains [selfHostedSMP emptyServerRolesOverride] of
        [ServerCfg {operator, roles}] -> do
          operator `shouldBe` Nothing
          rolesTuple roles `shouldBe` (True, True, False)
        cfgs -> expectationFailure $ "expected one self-hosted ServerCfg, got: " <> show cfgs
    it "self-hosted partial override keeps defaults for unset roles" $
      case agentServerCfgs SPSMP opDomains [selfHostedSMP (ServerRolesOverride Nothing Nothing (Just True))] of
        [ServerCfg {operator, roles}] -> do
          operator `shouldBe` Nothing
          rolesTuple roles `shouldBe` (True, True, True)
        cfgs -> expectationFailure $ "expected one self-hosted ServerCfg, got: " <> show cfgs
    it "self-hosted explicit No overrides a default-yes role" $
      case agentServerCfgs SPSMP opDomains [selfHostedSMP (ServerRolesOverride (Just False) Nothing Nothing)] of
        [ServerCfg {operator, roles}] -> do
          operator `shouldBe` Nothing
          rolesTuple roles `shouldBe` (False, True, False)
        cfgs -> expectationFailure $ "expected one self-hosted ServerCfg, got: " <> show cfgs
    it "operator-matched server without override inherits operator roles" $
      -- operator roles are all on; no override -> all inherited, including names
      case agentServerCfgs SPSMP opDomains [opMatchedSMP emptyServerRolesOverride] of
        [ServerCfg {operator, roles}] -> do
          operator `shouldBe` Just 1
          rolesTuple roles `shouldBe` (True, True, True)
        cfgs -> expectationFailure $ "expected one operator-matched ServerCfg, got: " <> show cfgs
    it "operator-matched server applies its override over operator roles" $
      -- operator roles are all on; override turns storage/names off, proxy inherits (on)
      case agentServerCfgs SPSMP opDomains [opMatchedSMP (ServerRolesOverride (Just False) Nothing (Just False))] of
        [ServerCfg {operator, roles}] -> do
          operator `shouldBe` Just 1
          rolesTuple roles `shouldBe` (False, True, False)
        cfgs -> expectationFailure $ "expected one operator-matched ServerCfg, got: " <> show cfgs
    it "two self-hosted servers resolve their three roles independently" $
      -- agentServerCfgs preserves input order
      let a = (newUserServer "smp://abcd@self.example.com" :: NewUserServer 'PSMP) {roles = ServerRolesOverride (Just False) (Just True) (Just True)}
          b = (newUserServer "smp://abcd@self2.example.com" :: NewUserServer 'PSMP) {roles = ServerRolesOverride (Just True) (Just False) Nothing}
       in case agentServerCfgs SPSMP opDomains [a, b] of
            [ServerCfg {operator = opA, roles = rolesA}, ServerCfg {operator = opB, roles = rolesB}] -> do
              (opA, opB) `shouldBe` (Nothing, Nothing)
              rolesTuple rolesA `shouldBe` (False, True, True)
              rolesTuple rolesB `shouldBe` (True, False, False)
            cfgs -> expectationFailure $ "expected two self-hosted ServerCfgs, got: " <> show cfgs
  describe "validateUserServers per-server names coverage" $ do
    it "self-hosted-only user without names servers warns USWNoNamesServers" $ do
      let (_errs, warns) = validateUserServers [selfHostedUser emptyServerRolesOverride] []
      warns `shouldSatisfy` elem (USWNoNamesServers Nothing)
    it "self-hosted user with a names server does not warn USWNoNamesServers" $ do
      let (_errs, warns) = validateUserServers [selfHostedUser (ServerRolesOverride Nothing Nothing (Just True))] []
      warns `shouldSatisfy` notElem (USWNoNamesServers Nothing)
  where
    testOp = operatorPopopxChat {operatorId = DBEntityId 1}
    opDomains = operatorDomains [testOp]
    -- host matches no operator domain -> self-hosted
    selfHostedSMP :: ServerRolesOverride -> NewUserServer 'PSMP
    selfHostedSMP r = (newUserServer "smp://abcd@self.example.com" :: NewUserServer 'PSMP) {roles = r}
    -- host matches operator domain example.invalid
    opMatchedSMP :: ServerRolesOverride -> NewUserServer 'PSMP
    opMatchedSMP r = (newUserServer "smp://abcd@smp1.example.invalid" :: NewUserServer 'PSMP) {roles = r}
    selfHostedUser :: ServerRolesOverride -> UpdatedUserOperatorServers
    selfHostedUser r =
      UpdatedUserOperatorServers
        { operator = Nothing,
          smpServers = [AUS SDBNew $ selfHostedSMP r],
          xftpServers = [],
          chatRelays = []
        }
    rolesTuple :: ServerRoles -> (Bool, Bool, Bool)
    rolesTuple ServerRoles {storage, proxy, names} = (storage, proxy, names)

deriving instance Eq User

deriving instance Eq UserServersError

deriving instance Eq UserServersWarning

valid :: UpdatedUserOperatorServers
valid =
  UpdatedUserOperatorServers
    { operator = Just operatorPopopxChat {operatorId = DBEntityId 1},
      smpServers = map (AUS SDBNew) popopxChatSMPServers,
      xftpServers = map (AUS SDBNew . presetServer True) $ L.toList popopxXFTPServers,
      chatRelays = map (AUCR SDBNew) popopxChatRelays
    }

invalidNoServers :: UpdatedUserOperatorServers
invalidNoServers = (valid :: UpdatedUserOperatorServers) {smpServers = []}

invalidDisabled :: UpdatedUserOperatorServers
invalidDisabled =
  (valid :: UpdatedUserOperatorServers)
    { smpServers = map (AUS SDBNew . (\srv -> (srv :: NewUserServer 'PSMP) {enabled = False})) popopxChatSMPServers
    }

invalidDisabledOp :: UpdatedUserOperatorServers
invalidDisabledOp =
  (valid :: UpdatedUserOperatorServers)
    { operator = Just operatorPopopxChat {operatorId = DBEntityId 1, enabled = False}
    }

invalidNoStorage :: UpdatedUserOperatorServers
invalidNoStorage =
  (valid :: UpdatedUserOperatorServers)
    { operator = Just operatorPopopxChat {operatorId = DBEntityId 1, smpRoles = allRoles {storage = False}}
    }

invalidDuplicateSrv :: UpdatedUserOperatorServers
invalidDuplicateSrv =
  (valid :: UpdatedUserOperatorServers)
    { smpServers = map (AUS SDBNew) $ popopxChatSMPServers <> [presetServer True "smp://abcd@smp1.example.invalid"]
    }

invalidNoChatRelays :: UpdatedUserOperatorServers
invalidNoChatRelays = (valid :: UpdatedUserOperatorServers) {chatRelays = []}

-- `chatRelays` is replaced wholesale below, so both fixtures carry their own pair no matter what
-- Operators/Presets.hs presets.
duplicateChatRelayName :: UpdatedUserOperatorServers
duplicateChatRelayName =
  (valid :: UpdatedUserOperatorServers)
    { chatRelays =
        map (AUCR SDBNew) $
          [ presetChatRelay True (mkRelayProfile "chat_relay_1" Nothing) ["example.invalid"] (either error id $ strDecode "https://smp1.example.invalid/r#Pz9qz7ZVljMofoRxiDDpL_w2DZSazK8IgafxqnWKv6Y"),
            presetChatRelay True (mkRelayProfile "chat_relay_1" Nothing) ["example.invalid"] (either error id $ strDecode "https://smp2.example.invalid/r#_qlQfogHGDJ8MAF2wKmkglRBM-xHR142gDJstKiGRQQ")
          ]
    }

invalidDuplicateChatRelayAddress :: UpdatedUserOperatorServers
invalidDuplicateChatRelayAddress =
  (valid :: UpdatedUserOperatorServers)
    { chatRelays =
        map (AUCR SDBNew) $
          [ presetChatRelay True (mkRelayProfile "chat_relay_4" Nothing) ["example.invalid"] duplicateAddr,
            presetChatRelay True (mkRelayProfile "chat_relay_5" Nothing) ["example.invalid"] duplicateAddr
          ]
    }

duplicateAddr :: ShortLinkContact
duplicateAddr = either error id $ strDecode "https://smp1.example.invalid/r#_qlQfogHGDJ8MAF2wKmkglRBM-xHR142gDJstKiGRQQ"
