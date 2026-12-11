# ITSM Demo – Jakarta EE 10 / JSF / PrimeFaces auf Kubernetes

Lern- und Vorzeigeprojekt: eine kleine IT-Service-Management-Anwendung (Tickets)
mit Jakarta EE 10 auf WildFly, PrimeFaces-Oberfläche und PostgreSQL, deployt auf minikube.

## Stand: Etappe 1 – Gerüst

- Maven-WAR-Projekt (Java 21, Jakarta EE 10 API, PrimeFaces 14)
- WildFly-34-Image mit PostgreSQL-Treiber als Modul und Datasource `java:jboss/datasources/ItsmDS`
- Kubernetes: Namespace `itsm`, PostgreSQL (Secret, PVC, Deployment, Service), Anwendung (Deployment, Service)
- Startseite (JSF/PrimeFaces, `@ViewScoped`, AJAX) zeigt den Datenbankstatus
- REST: `GET /itsm-demo/api/health`, `GET /itsm-demo/api/info`
- Unit-Test mit JUnit 5 und Mockito

## Projektstruktur

```
pom.xml
Dockerfile                  WildFly-Image (Treiber + Datasource + WAR)
docker/configure.cli        WildFly-CLI-Skript für Treiber und Datasource
k8s/                        Kubernetes-Manifeste (in Reihenfolge 00, 10, 20)
src/main/java/.../rest      JAX-RS
src/main/java/.../system    Services
src/main/java/.../web       JSF Backing Beans
src/main/webapp             XHTML-Seiten, web.xml, beans.xml
```

## Bauen und deployen (PowerShell)

```powershell
# 1. minikube starten (falls nicht schon läuft)
minikube start

# 2. Bauen und testen
mvn clean package

# 3. Image direkt in minikube bauen (kein Registry-Push nötig)
minikube image build -t itsm-demo:0.1.0 .

# 4. Deployen
kubectl apply -f k8s/

# 5. Warten, bis alles läuft
kubectl get pods -n itsm -w

# 6. Zugriff von Windows aus
# 6.a. über port-fowrard
kubectl port-forward -n itsm svc/itsm-demo 8080:8080
# 6.b. über tunnel
# - ingress controller wird als LoadBalancer Service definiert
#    ausführen im selben Terminal wo minikube läuft:
minikube kubectl -- patch svc -n ingress-nginx ingress-nginx-controller --type merge -p '{\"spec\":{\"type\":\"LoadBalancer\"}}'
#    oder mit kubectl und explizitem Kontext
kubectl --context minikube patch svc -n ingress-nginx ingress-nginx-controller --type merge -p '{\"spec\":{\"type\":\"LoadBalancer\"}}'
# - Tunnel starten (admin Terminal) -> Ports 80/443 werden gebunden
minikube tunnel
# - Setup Prüfen
kubectl get svc -n ingress-nginx ingress-nginx-controller

```

Dann im Browser: http://localhost:8080/itsm-demo/

### Keycloak und Ingress in Minikube einrichten

Die Browser-URLs für Anwendung und Keycloak werden über den Minikube-Ingress bereitgestellt:

- Anwendung: `http://itsm.itsm.test/itsm-demo/`
- Keycloak: `http://keycloak.itsm.test/realms/itsm`

Zuerst den Ingress-Addon aktivieren und die Ingress-IP des Minikube-Clusters ermitteln:

```powershell
minikube addons enable ingress
minikube ip
```

Tragen Sie in der Windows-Hosts-Datei
`C:\Windows\System32\drivers\etc\hosts` auf 127.0.0.1 (minikube tunnel),

```text
127.0.0.1  itsm.itsm.test
127.0.0.1  keycloak.itsm.test
```

Das Eintragen der Hosts-Datei erfordert eine Administrator-PowerShell.
Bei einer Änderung der Minikube-IP müssen sowohl die Hosts-Datei als auch die
`hostAliases`-Einträge in `k8s/20-app.yaml` aktualisiert werden.

`k8s/40-ingress.yaml` routet beide Hostnamen zu den Kubernetes-Services:

- `itsm.itsm.test` -> `itsm-demo:8080`
- `keycloak.itsm.test` -> `keycloak:8080`

Der Hostname `keycloak.itsm.test` ist in `k8s/30-keycloak.yaml` außerdem als
öffentlicher Keycloak-Hostname (`--hostname`) konfiguriert. Der Browser verwendet
dieses `issuer` und diese Adresse für den OIDC-Login.

WildFly verwendet für die interne Kommunikation mit Keycloak
`http://keycloak:8080/realms/itsm/protocol/openid-connect/certs` (`JWT_JWK_SET_URI`)
und für die öffentliche OIDC-Konfiguration
`http://keycloak.itsm.test/realms/itsm` (`OIDC_PROVIDER_URL`). Dadurch ist
Keycloak innerhalb des Clusters über den Kubernetes-Service erreichbar und bleibt
für den Browser über den Ingress öffentlich unter dem gleichen Hostnamen aufrufbar.
Diese beiden Adressen müssen zusammenpassen: `issuer`-Name und Realm müssen dieselben
sein wie in der Keycloak-Realm-Importdatei.

Nach dem Einrichten von Ingress und Hosts deployen beziehungsweise neu starten:

```powershell
kubectl apply -f k8s/
kubectl rollout restart deployment/itsm-demo -n itsm
kubectl rollout restart deployment/keycloak -n itsm
```

Prüfen Sie den Zugriff anschließend in einer normalen PowerShell:

```powershell
curl.exe -I http://itsm.itsm.test/itsm-demo/
curl.exe -I http://keycloak.itsm.test/realms/itsm
```

Die OIDC-Client-Weiterleitungsadresse muss zur Anwendung passen:
`http://itsm.itsm.test/itsm-demo/*` ist in `k8s/30-keycloak.yaml` als
`redirectUris` für `itsm-web` eingetragen.

## Neue Version deployen

```powershell
mvn clean package
minikube image build -t itsm-demo:0.1.0 .
kubectl rollout restart deployment/itsm-demo -n itsm
kubectl rollout status deployment/itsm-demo -n itsm --timeout=180s

# Smoke test: OIDC returns 401 for Ajax, redirect for normal page requests
mvn verify "-Ditsm.baseUrl=http://itsm.itsm.test/itsm-demo"
```

## Nützliche Befehle

```powershell
kubectl logs -n itsm deploy/itsm-demo -f          # WildFly-Log
kubectl describe pod -n itsm -l app=itsm-demo     # z.B. bei CrashLoopBackOff
kubectl exec -n itsm -it deploy/postgres -- psql -U itsm -d itsm
kubectl delete namespace itsm                     # alles entfernen (inkl. Daten)
```

## Geplante Etappen

1. Gerüst und Deployment auf minikube ✔
2. Domäne und Persistenz: Ticket-Entity (JPA), Service, Unit-Tests
3. Oberfläche: Ticketliste und Detailansicht mit PrimeFaces (DataTable, Dialoge)
4. REST-API und Automatisierung (Eskalation überfälliger Tickets per Timer)
5. Integrations- und Funktionstests
