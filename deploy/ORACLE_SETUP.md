# 오라클 클라우드 무료 서버에 현물 추세추종 봇 올리기

봇과 DB를 docker compose 로 한 서버에 띄웁니다. 서버 비용은 Always Free 범위라 0원입니다.
(오라클 화면 구성은 바뀔 수 있습니다. 메뉴 이름이 다르면 비슷한 항목을 찾으세요.)

## 1. 가입
1. https://www.oracle.com/cloud/free/ 에서 Free Tier 가입 (카드 인증 필요, 과금되지 않음)
2. **홈 리전(Home Region)을 South Korea Central (Seoul) 또는 South Korea North (Chuncheon) 으로 고르세요.**
   - 무료 서버는 홈 리전에만 만들 수 있고, 홈 리전은 나중에 바꿀 수 없습니다.
   - 미국 리전은 바이낸스가 API를 막으므로 안 됩니다.

## 2. 서버(인스턴스) 만들기
Compute → Instances → Create instance
- **Image**: Canonical Ubuntu 24.04
- **Shape**: Ampere `VM.Standard.A1.Flex`, **1 OCPU / 6 GB** (무료 한도 4 OCPU / 24 GB 안. 이 봇에는 충분)
- **Networking**: 기본 VCN, 공용 IPv4 할당(Assign public IPv4) 켜기
- **SSH keys**: "Generate a key pair" → **개인 키(private key) 다운로드** (다시 받을 수 없음)
- 부트 볼륨은 기본값(약 50GB, 무료 범위)

`Out of capacity` 오류가 나면 무료 서버 자리가 없는 것입니다. 다른 Availability Domain 을 고르거나, 몇 시간 뒤 다시 시도하세요.

## 3. (권장) 종량제(Pay As You Go) 전환 + 예산 알림
- 무료 계정은 **오래 한가한 서버를 회수**할 수 있습니다. 이 봇은 하루 한 번만 일해서 해당될 수 있습니다.
- Billing → Upgrade to Pay As You Go 로 전환하면 회수 대상에서 빠지고, **무료 범위 안에서 쓰면 여전히 0원**입니다.
- 실수로 유료 자원을 만들지 않도록 Billing → Budgets 에서 월 1달러 예산 알림을 걸어 두세요.

## 4. 서버 접속
맥 터미널에서:
```bash
chmod 400 ~/Downloads/ssh-key-*.key
ssh -i ~/Downloads/ssh-key-*.key ubuntu@<서버 공용 IP>
```

## 5. Docker 설치 (서버에서)
```bash
curl -fsSL https://get.docker.com | sudo sh
sudo usermod -aG docker ubuntu
exit   # 다시 접속해야 docker 권한이 적용됩니다
```

## 6. 코드 받기 (서버에서)
```bash
git clone https://github.com/gudals7856/biner.git
cd biner
```
저장소가 private 이면 GitHub 에서 Personal Access Token(읽기 전용)을 만들어 비밀번호 자리에 넣으세요.

## 7. .env 만들기 (서버에서)
```bash
nano .env
```
```
DB_PASSWORD=<새로 정한 긴 비밀번호>

# 처음에는 testnet 키 + dry-run 으로 띄워 동작만 확인
BINANCE_SPOT_API_KEY=<키>
BINANCE_SPOT_API_SECRET=<시크릿>
SPOT_TREND_DRY_RUN=true
# 운영 키로 바꿀 때만 아래 줄 추가 (없으면 testnet)
# BINANCE_SPOT_API_URL=https://api.binance.com

# 텔레그램 알림 (선택)
# TELEGRAM_BOT_TOKEN=<봇 토큰>
# TELEGRAM_CHAT_ID=<채팅 ID>
```
```bash
chmod 600 .env
mkdir -p logs && sudo chown 10001:10001 logs   # 봇 컨테이너 사용자가 로그를 쓸 수 있게
```

## 8. 실행
```bash
docker compose -f docker-compose.spot.yml up -d --build
docker logs -f biner-spot-bot     # Ctrl+C 로 빠져나와도 봇은 계속 돕니다
```
정상이면 시작 직후 이런 줄이 보입니다.
```
현물 추세추종 시작: BTCUSDT SMA100, 비중 0.5, dry-run=true, ...
[YYYY-MM-DD] 일봉 종가 ... / SMA100 ... → 하락 추세 (또는 상승 추세)
```
첫 빌드는 의존성 다운로드와 단위 테스트 때문에 몇 분 걸립니다. 테스트가 실패하면 이미지가 만들어지지 않습니다.

## 9. 운영 키 IP 제한
서버 공용 IP 확인:
```bash
curl -s https://ifconfig.me
```
바이낸스 운영 API 키를 만들 때 **TRADE + USER_DATA 만, 출금 끔, IP 제한 = 위 IP** 로 설정하세요.

## 자주 쓰는 명령
| 하고 싶은 것 | 명령 |
|---|---|
| 상태 보기 | `docker compose -f docker-compose.spot.yml ps` |
| 로그 보기 | `docker logs --tail 100 biner-spot-bot` |
| 봇 재시작 | `docker compose -f docker-compose.spot.yml restart bot` |
| 코드 업데이트 | `git pull && docker compose -f docker-compose.spot.yml up -d --build` |
| 봇 보유 상태 | `docker exec biner-spot-db psql -U biner -d trading_db -c "select * from spot_trend_positions"` |
| 멈추기 | `docker compose -f docker-compose.spot.yml down` (DB 데이터는 남음) |

서버가 재부팅돼도 `restart: unless-stopped` 라서 docker 가 봇과 DB를 다시 띄웁니다.
판단은 매일 UTC 00:00:30 (한국 09:00:30) 과 봇이 시작될 때 실행됩니다.
