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
        outputHash = "sha256-BqukCJVspzQXnNXThP6bZFlkQGhlCF7GbBZCSVDLUF4=";
      };

      elkfarm = pkgs.llvmPackages.stdenv.mkDerivation {
        pname = "elkfarm";
        inherit src version;

        nativeBuildInputs = [
          pkgs.jdk
          pkgs.which
        ];
        buildInputs = [
          pkgs.s2n-tls
          pkgs.openssl
          pkgs.zlib
        ];

        buildPhase = ''
          export HOME=$TMPDIR
          cp -r ${deps}/cache .cache && chmod -R u+w .cache
          cp -r ${deps}/coursier .coursier && chmod -R u+w .coursier
          export XDG_CACHE_HOME=$PWD/.cache
          export COURSIER_CACHE=$PWD/.coursier
          export COURSIER_MODE=offline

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
    in
    {
      packages.${system} = {
        default = elkfarm;
        inherit deps;
      };

      devShells.${system}.default = import ./shell.nix { inherit pkgs; };
    };
}
