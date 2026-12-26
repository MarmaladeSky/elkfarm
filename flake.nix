{
  description = "elkfarm - Elasticsearch/OpenSearch index migration tool";

  inputs.nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";

  outputs =
    { self, nixpkgs }:
    let
      system = "x86_64-linux";
      pkgs = nixpkgs.legacyPackages.${system};
      lib = pkgs.lib;

      version = lib.trim (builtins.readFile ./version);

      src = lib.fileset.toSource {
        root = ./.;
        fileset = lib.fileset.unions [
          ./build.mill
          ./mill
          ./src
          ./test
          ./version
          ./.scalafmt.conf
        ];
      };

      deps = pkgs.stdenvNoCC.mkDerivation {
        pname = "elkfarm-deps";
        inherit src version;

        nativeBuildInputs = [
          pkgs.curl
          pkgs.jdk
        ];

        SSL_CERT_FILE = "${pkgs.cacert}/etc/ssl/certs/ca-bundle.crt";
        impureEnvVars = lib.fetchers.proxyImpureEnvVars;

        buildPhase = ''
          export HOME=$TMPDIR
          export XDG_CACHE_HOME=$out/cache
          export COURSIER_CACHE=$out/coursier

          MILL_TEST_DRY_RUN_LAUNCHER_SCRIPT=1 sh ./mill > mill-launcher
          url=$(sed -n 1p mill-launcher)
          launcher=$(sed -n 2p mill-launcher)
          mkdir -p "$(dirname "$launcher")"
          curl -fL -o "$launcher" "$url"
          sed -i '1s|^#!/usr/bin/env sh$|#!/bin/sh|' "$launcher"
          chmod +x "$launcher"

          sh ./mill --no-daemon __.prepareOffline
          sh ./mill --no-daemon __.scalaNativeWorkerClasspath
          sh ./mill --no-daemon __.bridgeFullClassPath
          find $out -name '*.lock' -delete
          find $out -type d -empty -delete
        '';

        installPhase = "true";
        dontFixup = true;

        outputHashAlgo = "sha256";
        outputHashMode = "recursive";
        outputHash = "sha256-P+/jy+qrEJAb+sUPc1U5LZphKpSnyFfizJffYfsGo7E=";
      };

      # hostPkgs decides what the binary links against: `pkgs` gives the glibc
      # build the dev shell produces, `pkgs.pkgsStatic` a musl build from static
      # archives that runs on any x86_64 Linux.
      elkfarmWith =
        hostPkgs:
        let
          static = hostPkgs.stdenv.hostPlatform.isStatic;

          # The musl GCC is built without shared libraries, which folds the
          # unwinder into libgcc.a and leaves no libgcc_eh.a; clang still asks
          # for one on a static link, so hand it an empty archive.
          libgccEhStub = hostPkgs.runCommandCC "libgcc_eh-stub" { } ''
            mkdir -p $out/lib
            $AR rcs $out/lib/libgcc_eh.a
          '';

          #   fs2-io ------------> s2n --+
          #   fs2-core (hashing) --------+--> libcrypto (OpenSSL)
          #
          # nixpkgs builds s2n against aws-lc, a second crypto library the static
          # link cannot satisfy, so s2n is built against OpenSSL instead.
          # S2N_AWSLC_DIST_PKG forces aws-lc.
          s2n-tls = (hostPkgs.s2n-tls.override { aws-lc = hostPkgs.openssl; }).overrideAttrs (old: {
            cmakeFlags = lib.remove (lib.cmakeBool "S2N_AWSLC_DIST_PKG" true) old.cmakeFlags;
          });
        in
        hostPkgs.llvmPackages.stdenv.mkDerivation {
          pname = "elkfarm";
          inherit src version;

          nativeBuildInputs = [
            pkgs.jdk
            pkgs.which
          ];
          buildInputs = [
            s2n-tls
            hostPkgs.openssl
            hostPkgs.zlib
          ]
          ++ lib.optional static libgccEhStub;

          env = lib.optionalAttrs static { ELKFARM_STATIC = "1"; };

          buildPhase = ''
            export HOME=$TMPDIR
            cp -r ${deps}/cache .cache && chmod -R u+w .cache
            cp -r ${deps}/coursier .coursier && chmod -R u+w .coursier
            export XDG_CACHE_HOME=$PWD/.cache
            export COURSIER_CACHE=$PWD/.coursier
            export COURSIER_MODE=offline

            # Scala Native wants binaries literally named clang and clang++; a
            # cross toolchain prefixes them with its target triple. Mill refuses to
            # read files inside the workspace, hence TMPDIR.
            mkdir $TMPDIR/llvm-bin
            ln -s "$(command -v "$CC")" $TMPDIR/llvm-bin/clang
            ln -s "$(command -v "$CXX")" $TMPDIR/llvm-bin/clang++
            export LLVM_BIN=$TMPDIR/llvm-bin

            sh ./mill --no-daemon nativeLink
          '';

          installPhase = ''
            install -Dm755 out/nativeLink.dest/out $out/bin/elkfarm
          '';

          meta = {
            description = "Manage Elasticsearch indices via aliases";
            license = lib.licenses.asl20;
            mainProgram = "elkfarm";
            platforms = [ system ];
          };
        };

      elkfarm = elkfarmWith pkgs;
      elkfarm-static = elkfarmWith pkgs.pkgsStatic;
    in
    {
      packages.${system} = {
        default = elkfarm-static;
        static = elkfarm-static;
        glibc = elkfarm;
        inherit deps;
      };

      devShells.${system}.default = import ./shell.nix { inherit pkgs; };
    };
}
