{-# LANGUAGE DataKinds #-}
{-# LANGUAGE DuplicateRecordFields #-}
{-# LANGUAGE ForeignFunctionInterface #-}
{-# LANGUAGE LambdaCase #-}
{-# LANGUAGE OverloadedStrings #-}

-- The runtime consumption seam for the build-time obfuscated preset node lists.
--
-- The decoder and its data table live in the app layer (`POPOPX.h` ->
-- `popopx_preset_nodes_copy`, compiled from `PopopxPresetNodes.c` plus the
-- generated `PopopxPresetNodesData.generated.c`). This module only references
-- them, so the Nix-built Haskell archive never carries a preset data table of
-- its own; `cbits/preset_nodes_stub.c` supplies weak fallbacks for
-- archive-only consumers (CLI, macOS, Android core), where the provenance
-- markers read 0 and every `effective*` value below equals the static literals
-- in `Popopx.Chat.Operators.Presets` exactly.
--
-- Substitution is gated per kind by the `popopx_preset_nodes_<kind>_injected`
-- marker emitted by `scripts/preset-nodes/generate.py`: only a kind actually
-- injected at build time can replace the literals, so a stale placeholder
-- table compiled into a static library can never shadow fresh injected data,
-- and a fallback build never pretends to be injected. A list whose row count
-- does not match the literal list is ignored wholesale.
--
-- This module deliberately lives outside `Presets.hs`: production builds swap
-- that file wholesale through `scripts/ios/with-prod-overrides.sh`, and the
-- seam must survive the swap unchanged.
module Popopx.Chat.Operators.PresetNodes
  ( effectiveEnabledPopopxChatSMPServers,
    effectivePopopxXFTPServers,
    effectiveOperatorPopopxChat,
    effectiveAllPresetServers,
  )
where

import qualified Data.ByteString as BS
import Data.List (nub)
import Data.List.NonEmpty (NonEmpty ((:|)))
import qualified Data.List.NonEmpty as L
import Data.Maybe (fromMaybe, mapMaybe)
import Data.Text (Text)
import qualified Data.Text as T
import qualified Data.Text.Encoding as TE
import Foreign.C.String (CString)
import Foreign.C.Types (CChar, CInt (..), CSize (..))
import Foreign.Marshal.Alloc (free, mallocBytes)
import Foreign.Marshal.Utils (copyBytes)
import Foreign.Ptr (Ptr, nullPtr)
import Foreign.Storable (peek)
import Popopx.Chat.Operators
import Popopx.Chat.Operators.Presets
import Popopx.Messaging.Protocol
  ( ProtoServerWithAuth (..),
    ProtocolServer (..),
    SMPServer,
    XFTPServerWithAuth,
  )
import Popopx.Messaging.Transport.Client (TransportHost (..))
import System.IO.Unsafe (unsafePerformIO)

data PresetKind = PresetSMP | PresetXFTP

presetKindCode :: PresetKind -> CInt
presetKindCode PresetSMP = 0
presetKindCode PresetXFTP = 1

foreign import ccall unsafe "popopx_preset_nodes_copy"
  c_presetNodesCopy :: CInt -> Ptr CChar -> CSize -> IO CInt

-- Volatile wipe from cbits/preset_nodes_stub.c; the compiler cannot elide it.
foreign import ccall unsafe "popopx_preset_nodes_wipe_mem"
  c_presetNodesWipe :: Ptr CChar -> CSize -> IO ()

foreign import ccall unsafe "&popopx_preset_nodes_smp_injected"
  c_presetNodesSmpInjected :: Ptr CInt

foreign import ccall unsafe "&popopx_preset_nodes_xftp_injected"
  c_presetNodesXftpInjected :: Ptr CInt

injectedMarker :: PresetKind -> Ptr CInt
injectedMarker PresetSMP = c_presetNodesSmpInjected
injectedMarker PresetXFTP = c_presetNodesXftpInjected

-- | The decoded injected hosts for the kind, or Nothing when this build has no
-- injected data for it (marker 0, missing symbol resolved by the weak stub, or
-- any decode failure). The C scratch buffer is produced, copied into an
-- immutable ByteString, wiped and only then freed.
decodeInjectedHosts :: PresetKind -> IO (Maybe [Text])
decodeInjectedHosts kind = do
  marker <- peek (injectedMarker kind)
  if marker == 0
    then pure Nothing
    else decodeWith initialBufferSize
  where
    initialBufferSize = 4096 :: Int
    maxBufferSize = 1024 * 1024 :: Int
    decodeWith cap
      | cap > maxBufferSize = pure Nothing
      | otherwise = do
          buf <- (mallocBytes cap :: IO (Ptr CChar))
          rc <- c_presetNodesCopy (presetKindCode kind) buf (fromIntegral cap)
          case rc of
            0 -> do
              payload <- BS.packCString buf
              c_presetNodesWipe buf (fromIntegral cap)
              free buf
              pure (Just (filter (not . T.null) (T.splitOn "\n" (TE.decodeUtf8 payload))))
            -2 -> do
              free buf
              decodeWith (cap * 8)
            _ -> do
              free buf
              pure Nothing

replacePrimaryHost :: Text -> ProtocolServer p -> ProtocolServer p
replacePrimaryHost h srv@ProtocolServer {host = _ :| rest} =
  srv {host = THDomainName (T.unpack h) :| rest}

primaryHostText :: ProtocolServer p -> Text
primaryHostText ProtocolServer {host = h :| _} = transportHostText h

transportHostText :: TransportHost -> Text
transportHostText = \case
  THDomainName h -> T.pack h
  THOnionHost h -> TE.decodeUtf8 h
  THIPv4 (a1, a2, a3, a4) -> T.intercalate "." (map (T.pack . show) [a1, a2, a3, a4])
  THIPv6 (a1, a2, a3, a4) -> T.intercalate ":" (map (T.pack . show) [a1, a2, a3, a4])

xftpPrimaryHost :: XFTPServerWithAuth -> Text
xftpPrimaryHost (ProtoServerWithAuth srv _) = primaryHostText srv

parentDomainOf :: Text -> Maybe Text
parentDomainOf h = case T.splitOn "." h of
  _ : rest@(_ : _) -> Just (T.intercalate "." rest)
  _ -> Nothing

effectiveEnabledPopopxChatSMPServers :: NonEmpty SMPServer
{-# NOINLINE effectiveEnabledPopopxChatSMPServers #-}
effectiveEnabledPopopxChatSMPServers = unsafePerformIO $ do
  injectedHosts <- decodeInjectedHosts PresetSMP
  pure $ fromMaybe enabledPopopxChatSMPServers $ do
    hosts <- injectedHosts
    let rows = L.toList enabledPopopxChatSMPServers
    if length hosts == length rows
      then L.nonEmpty (zipWith replacePrimaryHost hosts rows)
      else Nothing

effectivePopopxXFTPServers :: NonEmpty XFTPServerWithAuth
{-# NOINLINE effectivePopopxXFTPServers #-}
effectivePopopxXFTPServers = unsafePerformIO $ do
  injectedHosts <- decodeInjectedHosts PresetXFTP
  pure $ fromMaybe popopxXFTPServers $ do
    hosts <- injectedHosts
    let rows = L.toList popopxXFTPServers
    if length hosts == length rows
      then L.nonEmpty (zipWith replaceXFTPPrimaryHost hosts rows)
      else Nothing
  where
    replaceXFTPPrimaryHost h (ProtoServerWithAuth srv auth) =
      ProtoServerWithAuth (replacePrimaryHost h srv) auth

-- The grouped-by-operator store path only sees rows whose hosts fall under one
-- of `serverDomains`; a substituted host outside every listed domain would be
-- re-emitted as DBNew on the next start and die on the UNIQUE constraint (see
-- the invariant comment above `popopxChatSMPServers`). Cover every effective
-- primary host by adding its parent domain when no existing entry already
-- covers it.
effectiveOperatorPopopxChat :: NewServerOperator
effectiveOperatorPopopxChat =
  operatorPopopxChat {serverDomains = serverDomains operatorPopopxChat <> extraDomains}
  where
    extraDomains =
      [ d
        | d <- nub (mapMaybe parentDomainOf primaryHosts),
          not (any (`T.isSuffixOf` d) (serverDomains operatorPopopxChat))
      ]
    primaryHosts =
      map primaryHostText (L.toList effectiveEnabledPopopxChatSMPServers)
        <> map xftpPrimaryHost (L.toList effectivePopopxXFTPServers)

effectiveAllPresetServers :: NonEmpty SMPServer
effectiveAllPresetServers = effectiveEnabledPopopxChatSMPServers <> chatRelaySMPServers

-- Integration probe for the iOS test bundle: writes the primary hosts of the
-- effective rows, "\n"-joined, with the same contract as the C decoder
-- (0 success, -1 unknown kind, -2 null buffer or too small).
foreign export ccall "popopx_chat_preset_effective_hosts"
  presetEffectiveHostsProbe :: CInt -> CString -> CSize -> IO CInt

presetEffectiveHostsProbe :: CInt -> CString -> CSize -> IO CInt
presetEffectiveHostsProbe kind buf cap
  | kind == 0 =
      serve (map primaryHostText (L.toList effectiveEnabledPopopxChatSMPServers))
  | kind == 1 =
      serve (map xftpPrimaryHost (L.toList effectivePopopxXFTPServers))
  | otherwise = pure (-1)
  where
    serve hosts = do
      let payload = TE.encodeUtf8 (T.intercalate "\n" hosts)
      if buf == nullPtr || cap < fromIntegral (BS.length payload) + 1
        then pure (-2)
        else do
          BS.useAsCString payload $ \src -> copyBytes buf src (fromIntegral (BS.length payload) + 1)
          pure 0
