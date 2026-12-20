cd /home/demxdev/w4-lead
tar -xzf /home/demxdev/w4-lead-src.tgz -C /home/demxdev/w4-lead 2>&1 | tail -15; echo tar_exit=${PIPESTATUS[0]}
tar -tzf /home/demxdev/w4-lead-src.tgz | wc -l