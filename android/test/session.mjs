import { execFileSync } from 'node:child_process'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

const out = mkdtempSync(join(tmpdir(), 'ash-gps-session-'))
try {
  execFileSync('javac', ['-d', out, 'native/java/com/ashdelivery/driver/GpsUploadSession.java',
    'test/GpsUploadSessionTest.java'], { stdio: 'inherit' })
  execFileSync('java', ['-cp', out, 'com.ashdelivery.driver.GpsUploadSessionTest'], { stdio: 'inherit' })
} finally {
  rmSync(out, { recursive: true, force: true })
}
