{-# LANGUAGE ForeignFunctionInterface #-}

-- | The Haskell end of the preset-node seam: the core asks the native library for the
-- tables that were compiled into it at build time, instead of carrying a copy of its own.
--
-- The symbols below live in @libapp-lib.dylib@ (popopx_preset_nodes_copy in
-- cpp/PopopxPresetNodes.c, the guard in cpp/popopx_guard.c). This dylib links with GHC's
-- default @-undefined,dynamic_lookup@, so they resolve against the image that loaded the
-- core at call time. Two properties follow:
--
--   * the core can never shadow the injected tables with a stale copy - it has none, and
--     the only decoder it can reach is the one the app shipped;
--   * with no app image around (or the guard denying the process, or the payload being
--     undecodable) every kind reads empty and the compiled placeholder templates stay in
--     effect, so a broken seam degrades to "no cluster" instead of a wrong cluster.
module Popopx.Chat.Operators.PresetNodes
  ( PresetNode (..),
    PresetNodeHosts (..),
    readPresetNodeHosts,
  )
where

import Control.Exception (bracket)
import Data.Bits (shiftL)
import qualified Data.ByteString.Char8 as B
import Foreign.C.Types (CChar, CInt (..), CSize (..))
import Foreign.Marshal.Alloc (free, mallocBytes)
import Foreign.Ptr (Ptr)

-- | One injected row: the bare hostname, and — when the private env supplied one — the
-- base64url root CA fingerprint that replaces the template's compiled pin. The tracked
-- Presets.hs carries placeholder pins only; a build without a private env therefore has
-- no key hash here and the placeholders stay in effect.
data PresetNode = PresetNode
  { nodeHost :: String,
    nodeKeyHash :: Maybe String
  }
  deriving (Eq, Show)

-- | Rows per kind, in the order generate.py was given them. Empty lists mean "no injection
-- available": callers keep the compiled placeholders for that kind.
data PresetNodeHosts = PresetNodeHosts
  { smpNodes :: [PresetNode],
    xftpNodes :: [PresetNode]
  }
  deriving (Eq, Show)

foreign import ccall unsafe "popopx_preset_nodes_copy"
  cPresetNodesCopy :: CInt -> Ptr CChar -> CSize -> IO CInt

foreign import ccall unsafe "popopx_guard_environment_ok"
  cGuardEnvironmentOk :: IO CInt

foreign import ccall unsafe "popopx_secure_wipe"
  cSecureWipe :: Ptr CChar -> CSize -> IO ()

-- | Reads both kinds through the native decoder. Every copy attempt re-asks the guard, so
-- a debugger that attached after startup gets nothing even on a later read.
readPresetNodeHosts :: IO PresetNodeHosts
readPresetNodeHosts = PresetNodeHosts <$> readKind smpKind <*> readKind xftpKind
  where
    -- Mirrors POPOPX_PRESET_NODES_SMP / POPOPX_PRESET_NODES_XFTP in PopopxPresetNodes.h.
    smpKind = 0
    xftpKind = 1

    -- Same grow schedule as the JNI helper: 8192 bytes, x8 per retry, give up past 1 MiB.
    readKind :: CInt -> IO [PresetNode]
    readKind kind = go 8192
      where
        maxCapacity = 1 `shiftL` 20
        go capacity
          | capacity > maxCapacity = pure []
          | otherwise = do
              allowed <- (/= 0) <$> cGuardEnvironmentOk
              if not allowed
                then pure []
                else do
                  (rc, payload) <-
                    bracket (mallocBytes capacity) (\buf -> cSecureWipe buf (fromIntegral capacity) >> free buf) $ \buf -> do
                      rc <- cPresetNodesCopy kind buf (fromIntegral capacity)
                      -- Copy out before the bracket wipe runs; the buffer never escapes.
                      payload <- if rc == 0 then Just . B.unpack <$> B.packCString buf else pure Nothing
                      pure (rc, payload)
                  case payload of
                    Just hosts -> pure (map parseNode $ filter (not . null) $ lines hosts)
                    Nothing
                      | rc == -2 -> go (capacity * 8)
                      | otherwise -> pure []

-- | A payload row is `host` or `host\x1fkeyhash` (US separator). Anything after a second
-- separator is ignored rather than guessed at.
parseNode :: String -> PresetNode
parseNode row = case break (== '\x1f') row of
  (h, _ : rest)
    | not (null rest) -> PresetNode h (Just $ takeWhile (/= '\x1f') rest)
  (h, _) -> PresetNode h Nothing
