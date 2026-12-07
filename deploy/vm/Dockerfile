# One image for the proxy, the demo origin and the CLI tools. Built on the VM itself, so
# nothing but Docker is needed there.
#
#   docker build -f deploy/vm/Dockerfile -t velocache .
FROM eclipse-temurin:25-jdk AS build
WORKDIR /src
COPY . .
RUN ./gradlew --no-daemon -q :proxy:bootJar :origin-api:bootJar :tools:installDist \
 && cp proxy/build/libs/proxy-*[!n].jar /proxy.jar \
 && cp origin-api/build/libs/origin-api-*[!n].jar /origin.jar \
 && cp -r tools/build/install/tools /tools

FROM eclipse-temurin:25-jre
RUN useradd --system --home /app velo
WORKDIR /app
COPY --from=build /proxy.jar /origin.jar ./
COPY --from=build /tools ./tools
USER velo
# The proxy by default; the compose file runs the origin and the demo load from the same image.
ENTRYPOINT ["java", "--enable-native-access=ALL-UNNAMED", "-jar", "/app/proxy.jar"]
