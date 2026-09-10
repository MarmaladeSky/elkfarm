/*
 * Copyright 2026 David Akermann
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package fs2.io.net

import cats.effect.{Async, Resource}
import com.comcast.ip4s.{Host, IpAddress, SocketAddress, UnixSocketAddress}

object ResolvingNetwork {

  def apply[F[_]: Async](underlying: Network[F])(
      resolve: Host => F[IpAddress]
  ): Network[F] =
    new Network.AsyncProviderBasedNetwork[F] {

      def mkIpSocketsProvider: IpSocketsProvider[F] =
        new IpSocketsProvider[F] {
          def connectIp(
              address: SocketAddress[Host],
              options: List[SocketOption]
          ): Resource[F, Socket[F]] =
            Resource.eval(resolve(address.host)).flatMap { ip =>
              underlying.connect(SocketAddress(ip, address.port), options)
            }

          def bindIp(
              address: SocketAddress[Host],
              options: List[SocketOption]
          ): Resource[F, ServerSocket[F]] =
            underlying.bind(address, options)
        }

      def mkUnixSocketsProvider: UnixSocketsProvider[F] =
        new UnixSocketsProvider[F] {
          def connectUnix(
              address: UnixSocketAddress,
              options: List[SocketOption]
          ): Resource[F, Socket[F]] =
            underlying.connect(address, options)

          def bindUnix(
              address: UnixSocketAddress,
              options: List[SocketOption]
          ): Resource[F, ServerSocket[F]] =
            underlying.bind(address, options)
        }

      def mkIpDatagramSocketsProvider: IpDatagramSocketsProvider[F] =
        new IpDatagramSocketsProvider[F] {
          def bindDatagramSocket(
              address: SocketAddress[Host],
              options: List[SocketOption]
          ): Resource[F, DatagramSocket[F]] =
            underlying.bindDatagramSocket(address, options)
        }

      def mkUnixDatagramSocketsProvider: UnixDatagramSocketsProvider[F] =
        new UnixDatagramSocketsProvider[F] {
          def bindDatagramSocket(
              address: UnixSocketAddress,
              options: List[SocketOption]
          ): Resource[F, DatagramSocket[F]] =
            underlying.bindDatagramSocket(address, options)
        }
    }
}
