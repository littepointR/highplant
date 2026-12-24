fn add(left: i32, right: i32) -> i32 {
    left + right
}

fn main() {
    let answer = add(20, 22);
    println!("Hello from highplant! {answer}");
}

#[test]
fn check_answer() {
    assert_eq!(add(20, 22), 42);
}
